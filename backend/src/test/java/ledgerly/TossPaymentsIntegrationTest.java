package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import ledgerly.ledger.Ledger;
import ledgerly.payments.PaymentRecovery;
import ledgerly.payments.PaymentService;
import ledgerly.platform.SystemActor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;

/**
 * Card payments through Toss Payments, against a real PostgreSQL and a stand-in for Toss
 * ({@link FakeToss}) that the application's real HTTP client talks to. Nothing here needs a Toss
 * account or a key; what that leaves unproven is listed in the README.
 *
 * <p>Every race starts its callers behind a latch and checks both what each caller was told and
 * what the database holds afterwards.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TossPaymentsIntegrationTest extends BillingTestSupport {
	private static final String TOSS = "TOSS";
	private static Tenant shared;

	@Autowired FakeToss toss;
	@Autowired PaymentService payments;
	@Autowired PaymentRecovery recovery;
	@Value("${ledgerly.toss.webhook-security-key}") String webhookKey;

	synchronized Tenant tenant() {
		if (shared == null) {
			shared = newTenant();
		}
		return shared;
	}

	long sql(Tenant tenant, String sql, Object... args) {
		return scoped(tenant, () -> jdbc.queryForObject(sql, Long.class, args));
	}

	// --- Helpers ------------------------------------------------------------------------------

	/** An invoice for {@code quantity} pieces at 1,000 plus 10% tax, in a world of its own. */
	Reply newInvoice(Tenant t, long quantity) {
		World world = newWorld(t);
		return invoice(world, shippedOrder(world, newItem(t, 1_000), quantity));
	}

	/** An attempt and the payment a customer has authenticated for it at the gateway. */
	record Started(UUID attemptId, String orderId, long amount, FakeToss.Payment payment) {}

	Reply start(Tenant t, UUID invoiceId) {
		return call("POST", "/api/invoices/" + invoiceId + "/payment-attempts", login(t.accounting()), null);
	}

	Started started(Tenant t, Reply invoice) {
		JsonNode attempt = created(start(t, invoice.id())).body().get("attempt");
		String orderId = attempt.get("orderId").asString();
		long amount = attempt.get("amount").asLong();
		return new Started(UUID.fromString(attempt.get("id").asString()), orderId, amount, toss.authenticate(orderId, amount));
	}

	Reply confirm(Tenant t, String orderId, String paymentKey, long amount) {
		return call("POST", "/api/payments/confirm", login(t.accounting()),
				"{\"paymentKey\":\"" + paymentKey + "\",\"orderId\":\"" + orderId + "\",\"amount\":" + amount + "}");
	}

	Reply confirm(Tenant t, Started s) {
		return confirm(t, s.orderId(), s.payment().paymentKey, s.amount());
	}

	/** Starts and pays an invoice in full. */
	Started paid(Tenant t, Reply invoice) {
		Started s = started(t, invoice);
		assertThat(ok(confirm(t, s)).text("status")).isEqualTo("DONE");
		return s;
	}

	Reply attempt(Tenant t, UUID attemptId) {
		return ok(call("GET", "/api/payment-attempts/" + attemptId, login(t.accounting()), null));
	}

	Reply cancel(Tenant t, UUID attemptId, Long amount, String key) {
		return call("POST", "/api/payment-attempts/" + attemptId + "/cancel", login(t.accounting()),
				"{\"reason\":\"customer changed their mind\"" + (amount == null ? "" : ",\"amount\":" + amount) + "}",
				"Idempotency-Key", key);
	}

	/**
	 * The gateway takes the money and the server dies before it can book anything: the confirm call
	 * fails after the gateway's answer. Leaves the attempt CONFIRMING and the payment DONE at the gateway.
	 */
	void crashAfterTheGatewaySaidYes(Tenant t, Started s) {
		Runnable heal = payments.injectFault(orderId -> {
			if (orderId.equals(s.orderId())) {
				throw new IllegalStateException("simulated crash after the gateway confirmed");
			}
		});
		try {
			assertThat(confirm(t, s).status()).isEqualTo(500);
		} finally {
			heal.run();
		}
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("CONFIRMING");
		assertThat(s.payment().status).isEqualTo("DONE");
		assertThat(receiptsOf(t, s.attemptId())).isEmpty();
	}

	/** Every receipt ever booked for an attempt, oldest first: status and amount. */
	List<Map<String, Object>> receiptsOf(Tenant t, UUID attemptId) {
		return scoped(t, () -> jdbc.queryForList(
				"SELECT id, receipt_no, status, amount, applied_amount, created_by FROM receipts WHERE payment_attempt_id = ? ORDER BY created_at, id",
				attemptId));
	}

	/** Delivers a notification the way Toss would: signed with the webhook security key, sent now. */
	Reply notifyToss(String body) {
		return notifyToss(body, webhookKey, OffsetDateTime.now());
	}

	Reply notifyToss(String body, String key, OffsetDateTime sentAt) {
		List<String> headers = new ArrayList<>();
		if (key != null) {
			// As Toss sends it: several signatures, each with its own prefix, and any one of them may be the match.
			headers.addAll(List.of("tosspayments-webhook-signature", "v1:bm90LXRoaXMtb25l,v1:" + sign(key, body, sentAt.toString()),
					"tosspayments-webhook-transmission-time", sentAt.toString()));
		}
		return call("POST", "/webhooks/toss", null, body, headers.toArray(String[]::new));
	}

	static String sign(String key, String body, String sentAt) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return Base64.getEncoder().encodeToString(mac.doFinal((body + ":" + sentAt).getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** The inbox key of a notification: what the application derives from order, status and last transaction. */
	String eventId(String body) {
		try {
			JsonNode data = json.readTree(body).get("data");
			String text = data.get("orderId").asString() + "|" + data.get("status").asString() + "|"
					+ data.get("lastTransactionKey").asString();
			return "PSC-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))
					.substring(0, 48);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	Map<String, Object> tossEvent(String eventId) {
		return jdbc.queryForList("SELECT * FROM bank_event_status(?, ?)", TOSS, eventId).stream().findFirst().orElse(null);
	}

	/** Stores a notification and runs the worker until it has reached an end state; returns that state. */
	String deliver(String body) {
		assertThat(ok(notifyToss(body)).text("status")).isIn("STORED", "DUPLICATE");
		String eventId = eventId(body);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
		while (true) {
			worker.runOnce();
			String status = (String) tossEvent(eventId).get("status");
			if (!status.equals("RECEIVED") && !status.equals("PROCESSING")) {
				return status;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Toss event " + eventId + " is still " + status + ": " + tossEvent(eventId));
			}
			try {
				Thread.sleep(100);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}
	}

	long clearing(List<JsonNode> entries) {
		return entries.stream().mapToLong(entry -> movement(entry, Ledger.GATEWAY_CLEARING)).sum();
	}

	// --- The path -----------------------------------------------------------------------------

	@Test
	void aCardPaymentIsConfirmedOnceBookedAsAReceiptAndPostedToTheClearingAccount() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		assertThat(invoice.number("total")).isEqualTo(11_000);

		// Starting a payment moves money: sales may look but not start.
		refused(call("POST", "/api/invoices/" + invoice.id() + "/payment-attempts", login(t.sales()), null), 403, "FORBIDDEN");
		Reply begun = created(start(t, invoice.id()));
		JsonNode attempt = begun.body().get("attempt");
		// The server decided the amount, and made up an order id the gateway accepts.
		assertThat(attempt.get("amount").asLong()).isEqualTo(11_000);
		assertThat(attempt.get("status").asString()).isEqualTo("READY");
		assertThat(attempt.get("orderId").asString()).matches("[A-Za-z0-9_=-]{6,64}");
		assertThat(begun.text("clientKey")).startsWith("test_ck_");
		assertThat(begun.text("customerKey")).hasSizeBetween(22, 255);
		UUID attemptId = UUID.fromString(attempt.get("id").asString());
		String orderId = attempt.get("orderId").asString();

		FakeToss.Payment payment = toss.authenticate(orderId, 11_000);
		Reply confirmed = ok(confirm(t, orderId, payment.paymentKey, 11_000));
		assertThat(confirmed.text("status")).isEqualTo("DONE");
		UUID receiptId = UUID.fromString(confirmed.text("receiptId"));

		// The gateway was asked once, with our secret key and an idempotency key tied to the attempt.
		assertThat(payment.confirmExecutions.get()).isEqualTo(1);
		assertThat(payment.idempotencyKeys).containsExactly("confirm-" + attemptId);

		// One receipt, from the gateway, on the invoice it was started for.
		Reply receipt = receipt(t, receiptId);
		assertThat(receipt.text("source")).isEqualTo(TOSS);
		assertThat(receipt.text("status")).isEqualTo("APPLIED");
		assertThat(receipt.number("amount")).isEqualTo(11_000);
		assertThat(receipt.body().get("bankAccountNo").isNull()).isTrue();
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");

		// The money is owed by the gateway, not in the bank: Dr gateway clearing / Cr receivables.
		List<JsonNode> entries = entries(t, "RECEIPT", receipt.text("receiptNo"));
		assertThat(entries).hasSize(1);
		assertBalanced(entries);
		assertThat(movement(entries.get(0), Ledger.GATEWAY_CLEARING)).isEqualTo(11_000);
		assertThat(movement(entries.get(0), Ledger.RECEIVABLE)).isEqualTo(-11_000);
		assertThat(movement(entries.get(0), Ledger.CASH)).isZero();

		// The page reloads, the user clicks again: the same answer, nothing new at the gateway or in the books.
		Reply again = ok(confirm(t, orderId, payment.paymentKey, 11_000));
		assertThat(again.text("receiptId")).isEqualTo(receiptId.toString());
		assertThat(payment.confirmExecutions.get()).isEqualTo(1);
		assertThat(receiptsOf(t, attemptId)).hasSize(1);

		// Who did it is on record.
		assertThat(scoped(t, () -> jdbc.queryForObject("""
				SELECT actor_user_id FROM audit_log WHERE tenant_id = ? AND target_type = 'PAYMENT_ATTEMPT' AND target_id = ?
				  AND action = 'PAYMENT_CONFIRMED'""", UUID.class, t.id(), attemptId.toString()))).isEqualTo(userId(t.accounting()));

		// Nothing is left to pay, and the receipt cannot be taken out of the books by hand.
		refused(start(t, invoice.id()), 409, "NOTHING_TO_PAY");
		refused(call("POST", "/api/receipts/" + receiptId + "/reverse", login(t.accounting()), "{\"reason\":\"by hand\"}"), 409,
				"GATEWAY_RECEIPT");
		assertThat(ok(call("GET", "/api/invoices/" + invoice.id() + "/payment-attempts", login(t.sales()), null)).body()).hasSize(1);
		assertReconciled(t);
	}

	@Test
	void aChangedAmountAForeignOrderOrAGatewayThatDisagreesBooksNothing() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);

		// The amount in the return URL was edited: refused before the gateway is asked anything.
		refused(confirm(t, s.orderId(), s.payment().paymentKey, 1_000), 409, "AMOUNT_MISMATCH");
		refused(confirm(t, s.orderId(), s.payment().paymentKey, 11_001), 409, "AMOUNT_MISMATCH");
		refused(confirm(t, "LG-" + UUID.randomUUID().toString().replace("-", ""), s.payment().paymentKey, 11_000), 404,
				"PAYMENT_ATTEMPT_NOT_FOUND");
		assertThat(s.payment().confirmCalls.get()).isZero();
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("READY");

		// Paid properly; a second payment key for the same attempt is not accepted afterwards.
		ok(confirm(t, s));
		FakeToss.Payment second = toss.authenticate(s.orderId() + "x", 11_000);
		refused(confirm(t, s.orderId(), second.paymentKey, 11_000), 409, "PAYMENT_KEY_MISMATCH");
		assertThat(second.confirmCalls.get()).isZero();

		// The gateway confirms, but reports another amount than the attempt's: nobody guesses, nothing is booked.
		Reply other = newInvoice(t, 3);
		Started odd = started(t, other);
		odd.payment().reportedTotal = 3_000;
		refused(confirm(t, odd), 409, "PAYMENT_NEEDS_REVIEW");
		Reply review = attempt(t, odd.attemptId());
		assertThat(review.text("status")).isEqualTo("REVIEW");
		assertThat(review.text("failureCode")).isEqualTo("AMOUNT_MISMATCH");
		assertThat(receiptsOf(t, odd.attemptId())).isEmpty();
		assertThat(invoiceById(t, other.id()).text("status")).isEqualTo("OPEN");
		// It stays that way: a notification about it books nothing either.
		assertThat(deliver(toss.webhook(odd.payment()))).isEqualTo("PROCESSED");
		assertThat(receiptsOf(t, odd.attemptId())).isEmpty();
		refused(confirm(t, odd), 409, "PAYMENT_NOT_PAYABLE");
	}

	@Test
	void aPaymentTheGatewayRefusesFailsAndTheInvoiceCanBePaidWithANewAttempt() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		s.payment().confirmFault = "REJECT";

		Reply refusedReply = confirm(t, s);
		refused(refusedReply, 409, "PAYMENT_REJECTED");
		assertThat(refusedReply.text("message")).contains("REJECT_CARD_COMPANY");
		Reply failed = attempt(t, s.attemptId());
		assertThat(failed.text("status")).isEqualTo("FAILED");
		assertThat(failed.text("failureCode")).isEqualTo("REJECT_CARD_COMPANY");
		assertThat(receiptsOf(t, s.attemptId())).isEmpty();
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("OPEN");
		refused(confirm(t, s), 409, "PAYMENT_NOT_PAYABLE");

		Started retry = paid(t, invoice);
		assertThat(retry.orderId()).isNotEqualTo(s.orderId());
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");
		assertReconciled(t);
	}

	// --- Races --------------------------------------------------------------------------------

	@Test
	void twentyIdenticalConfirmCallsChargeOnceAndBookOneReceiptAndOneEntry() throws Exception {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);

		List<Reply> replies = race(RACERS, () -> confirm(t, s));

		// Every caller is told the payment is done, and told about the same receipt.
		assertThat(count(replies, 200)).as(String.valueOf(replies)).isEqualTo(RACERS);
		assertThat(replies.stream().map(r -> r.text("receiptId")).distinct()).hasSize(1);
		assertThat(replies).allSatisfy(r -> assertThat(r.text("status")).isEqualTo("DONE"));
		// The gateway took the money once. How many callers reach it is timing: on a nearby database the
		// first caller can finish before the rest ask, and they are then answered from the stored result.
		assertThat(s.payment().confirmCalls.get()).isGreaterThanOrEqualTo(1);
		assertThat(s.payment().confirmExecutions.get()).isEqualTo(1);
		assertThat(s.payment().idempotencyKeys).containsExactly("confirm-" + s.attemptId());
		// One receipt, one entry, the invoice paid once.
		List<Map<String, Object>> receipts = receiptsOf(t, s.attemptId());
		assertThat(receipts).hasSize(1);
		assertThat(entries(t, "RECEIPT", (String) receipts.get(0).get("receipt_no"))).hasSize(1);
		Reply after = invoiceById(t, invoice.id());
		assertThat(after.number("paidAmount")).isEqualTo(11_000);
		assertThat(after.text("status")).isEqualTo("PAID");
		assertReconciled(t);
	}

	@Test
	void twentyIdenticalWebhooksBecomeOneEventAndOneReceipt() throws Exception {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		crashAfterTheGatewaySaidYes(t, s);
		String body = toss.webhook(s.payment());

		List<Reply> replies = race(RACERS, () -> {
			Reply reply = notifyToss(body);
			worker.runOnce();
			return reply;
		});

		assertThat(count(replies, 200)).isEqualTo(RACERS);
		assertThat(replies.stream().filter(r -> r.text("status").equals("STORED"))).hasSize(1);
		assertThat(replies.stream().filter(r -> r.text("status").equals("DUPLICATE"))).hasSize(RACERS - 1);
		assertThat(deliver(body)).isEqualTo("PROCESSED");
		long stored = asOwner(db -> db.queryForObject("SELECT count(*) FROM bank_events WHERE source = 'TOSS' AND event_id = ?",
				Long.class, eventId(body)));
		assertThat(stored).isEqualTo(1);
		List<Map<String, Object>> receipts = receiptsOf(t, s.attemptId());
		assertThat(receipts).hasSize(1);
		// Booked by the worker, so by the system actor.
		assertThat(receipts.get(0).get("created_by")).isEqualTo(SystemActor.ID);
		assertThat(entries(t, "RECEIPT", (String) receipts.get(0).get("receipt_no"))).hasSize(1);
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("DONE");
		assertThat(invoiceById(t, invoice.id()).number("paidAmount")).isEqualTo(11_000);
		assertThat(s.payment().confirmExecutions.get()).isEqualTo(1);
		assertReconciled(t);
	}

	@Test
	void aConfirmCallRacingWithItsWebhookBooksOneReceipt() throws Exception {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		// What Toss will say once the payment is done; some copies arrive before our confirm has finished.
		String body = toss.webhook(s.payment()).replace("\"status\":\"IN_PROGRESS\"", "\"status\":\"DONE\"");

		List<Callable<Reply>> tasks = new ArrayList<>();
		for (int i = 0; i < RACERS / 2; i++) {
			tasks.add(() -> confirm(t, s));
			tasks.add(() -> {
				Reply reply = notifyToss(body);
				worker.runOnce();
				return reply;
			});
		}
		List<Reply> replies = race(tasks);

		assertThat(count(replies, 200)).as(String.valueOf(replies)).isEqualTo(RACERS);
		// A notification that came too early found the payment unconfirmed and booked nothing; that is all it may do.
		assertThat(deliver(body)).isEqualTo("PROCESSED");
		// And one that comes after everything is over changes nothing.
		assertThat(deliver(toss.webhook(s.payment()))).isEqualTo("PROCESSED");
		assertThat(s.payment().confirmExecutions.get()).isEqualTo(1);
		List<Map<String, Object>> receipts = receiptsOf(t, s.attemptId());
		assertThat(receipts).hasSize(1);
		assertThat(entries(t, "RECEIPT", (String) receipts.get(0).get("receipt_no"))).hasSize(1);
		assertThat(invoiceById(t, invoice.id()).number("paidAmount")).isEqualTo(11_000);
		assertReconciled(t);
	}

	@Test
	void twentyPaymentAttemptsOnOneInvoiceNeverPayItTwice() throws Exception {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		// Twenty people open the payment window for the same invoice before anybody has paid.
		List<Started> attempts = new ArrayList<>();
		for (int i = 0; i < RACERS; i++) {
			attempts.add(started(t, invoice));
		}

		List<Callable<Reply>> tasks = new ArrayList<>();
		attempts.forEach(s -> tasks.add(() -> confirm(t, s)));
		List<Reply> replies = race(tasks);

		// All twenty really paid at the gateway, so all twenty are booked; none of that money is lost.
		assertThat(count(replies, 200)).as(String.valueOf(replies)).isEqualTo(RACERS);
		assertThat(replies.stream().map(r -> r.text("receiptId")).distinct()).hasSize(RACERS);
		// But the invoice took exactly what it was owed, once. The other nineteen payments stand as unapplied money.
		Reply after = invoiceById(t, invoice.id());
		assertThat(after.number("paidAmount")).isEqualTo(11_000);
		assertThat(after.number("openAmount")).isZero();
		assertThat(after.text("status")).isEqualTo("PAID");
		assertThat(sql(t, "SELECT coalesce(sum(amount), 0) FROM receipt_applications WHERE tenant_id = ? AND invoice_id = ?",
				t.id(), invoice.id())).isEqualTo(11_000);
		assertThat(sql(t, """
				SELECT count(*) FROM receipts r JOIN payment_attempts a ON a.tenant_id = r.tenant_id AND a.id = r.payment_attempt_id
				WHERE a.invoice_id = ? AND r.status = 'UNMATCHED' AND r.applied_amount = 0""", invoice.id())).isEqualTo(RACERS - 1);
		assertThat(sql(t, """
				SELECT coalesce(sum(r.amount), 0) FROM receipts r
				JOIN payment_attempts a ON a.tenant_id = r.tenant_id AND a.id = r.payment_attempt_id WHERE a.invoice_id = ?""",
				invoice.id())).isEqualTo(RACERS * 11_000L);
		assertReconciled(t);

		// The surplus is returned through the gateway; each return takes its receipt out of the books.
		Started surplus = attempts.stream().filter(s -> receiptsOf(t, s.attemptId()).get(0).get("status").equals("UNMATCHED"))
				.findFirst().orElseThrow();
		assertThat(ok(cancel(t, surplus.attemptId(), null, key())).text("status")).isEqualTo("CANCELED");
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");
		assertReconciled(t);
	}

	// --- Failure between the two systems -----------------------------------------------------------

	@Test
	void aCrashAfterTheGatewaySaidYesIsRepairedByAskingTheGateway() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		crashAfterTheGatewaySaidYes(t, s);
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("OPEN");

		// The recovery job finds it without knowing any tenant.
		assertThat(jdbc.queryForList("SELECT id FROM payment_attempts_pending(0, 3600, 100000)", UUID.class)).contains(s.attemptId());
		assertThat(jdbc.queryForList("SELECT id FROM payment_attempts_pending(86400, 3600, 100000)", UUID.class))
				.doesNotContain(s.attemptId());

		payments.recover(t.id(), s.attemptId());
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("DONE");
		List<Map<String, Object>> receipts = receiptsOf(t, s.attemptId());
		assertThat(receipts).hasSize(1);
		assertThat(receipts.get(0).get("created_by")).isEqualTo(SystemActor.ID);
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");

		// Again, and through the user's own retry: nothing more happens.
		payments.recover(t.id(), s.attemptId());
		assertThat(ok(confirm(t, s)).text("status")).isEqualTo("DONE");
		assertThat(receiptsOf(t, s.attemptId())).hasSize(1);
		assertThat(s.payment().confirmExecutions.get()).isEqualTo(1);
		assertReconciled(t);
	}

	@Test
	void whenTheGatewayDoesNotAnswerNothingIsBookedUntilItsStateIsKnown() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		s.payment().confirmFault = "DOWN";

		// No answer is not a "no": the attempt is neither failed nor booked.
		refused(confirm(t, s), 502, "PAYMENT_PENDING");
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("CONFIRMING");
		assertThat(receiptsOf(t, s.attemptId())).isEmpty();
		// Still down: recovery cannot conclude anything either, and leaves it.
		assertThatThrownBy(() -> payments.recover(t.id(), s.attemptId())).isInstanceOf(RuntimeException.class);
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("CONFIRMING");

		// The gateway is back. It never executed our request, so recovery sends it again under the same key.
		s.payment().confirmFault = null;
		payments.recover(t.id(), s.attemptId());
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("DONE");
		assertThat(s.payment().confirmExecutions.get()).isEqualTo(1);
		assertThat(s.payment().idempotencyKeys).containsExactly("confirm-" + s.attemptId());
		assertThat(receiptsOf(t, s.attemptId())).hasSize(1);
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");

		// An attempt nobody ever came back to is retired, and cannot be confirmed afterwards.
		Reply second = newInvoice(t, 2);
		Started abandoned = started(t, second);
		payments.recover(t.id(), abandoned.attemptId());
		assertThat(attempt(t, abandoned.attemptId()).text("status")).isEqualTo("READY");
		asOwner(db -> db.update("UPDATE payment_attempts SET created_at = now() - interval '2 hours' WHERE id = ?",
				abandoned.attemptId()));
		payments.recover(t.id(), abandoned.attemptId());
		assertThat(attempt(t, abandoned.attemptId()).text("status")).isEqualTo("EXPIRED");
		refused(confirm(t, abandoned), 409, "PAYMENT_NOT_PAYABLE");
		assertThat(abandoned.payment().confirmCalls.get()).isZero();
		assertReconciled(t);
	}

	// --- Webhooks -----------------------------------------------------------------------------

	@Test
	void aCancelThatOvertakesThePaymentIsBookedAfterItAndALateDoneChangesNothing() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		crashAfterTheGatewaySaidYes(t, s);
		String done = toss.webhook(s.payment());
		toss.cancelElsewhere(s.payment(), null);
		String canceled = toss.webhook(s.payment());

		// The cancel arrives first, for a payment our books do not have yet.
		assertThat(deliver(canceled)).isEqualTo("PROCESSED");
		Reply after = attempt(t, s.attemptId());
		assertThat(after.text("status")).isEqualTo("CANCELED");
		assertThat(after.number("canceledAmount")).isEqualTo(11_000);
		// The payment was booked and then taken back: both are on record, and they cancel out.
		List<Map<String, Object>> receipts = receiptsOf(t, s.attemptId());
		assertThat(receipts).hasSize(1);
		assertThat(receipts.get(0).get("status")).isEqualTo("REVERSED");
		List<JsonNode> entries = entries(t, "RECEIPT", (String) receipts.get(0).get("receipt_no"));
		assertThat(entries).hasSize(2);
		assertBalanced(entries);
		assertThat(clearing(entries)).isZero();
		assertThat(entries.get(1).get("reversesEntryId").asLong()).isEqualTo(entries.get(0).get("id").asLong());
		Reply open = invoiceById(t, invoice.id());
		assertThat(open.text("status")).isEqualTo("OPEN");
		assertThat(open.number("paidAmount")).isZero();
		assertThat(sql(t, "SELECT count(*) FROM payment_cancels WHERE tenant_id = ? AND attempt_id = ?", t.id(), s.attemptId())).isEqualTo(1);

		// The payment's own notification arrives late. It is a new event, and it changes nothing.
		assertThat(ok(notifyToss(done)).text("status")).isEqualTo("STORED");
		assertThat(deliver(done)).isEqualTo("PROCESSED");
		assertThat(deliver(canceled)).isEqualTo("PROCESSED");
		assertThat(receiptsOf(t, s.attemptId())).hasSize(1);
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("CANCELED");
		assertThat(entries(t, "RECEIPT", (String) receipts.get(0).get("receipt_no"))).hasSize(2);
		assertReconciled(t);
	}

	@Test
	void aPartialCancelReversesTheReceiptAndRebooksWhatIsLeft() throws Exception {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = paid(t, invoice);
		UUID first = (UUID) receiptsOf(t, s.attemptId()).get(0).get("id");

		// 3,000 of 11,000 goes back to the payer.
		refused(call("POST", "/api/payment-attempts/" + s.attemptId() + "/cancel", login(t.sales()), "{\"reason\":\"x\"}",
				"Idempotency-Key", key()), 403, "FORBIDDEN");
		refused(cancel(t, s.attemptId(), 11_001L, key()), 409, "EXCEEDS_BALANCE");
		String key = key();
		Reply partial = ok(cancel(t, s.attemptId(), 3_000L, key));
		assertThat(partial.text("status")).isEqualTo("PARTIAL_CANCELED");
		assertThat(partial.number("canceledAmount")).isEqualTo(3_000);
		// Nothing was edited: the first receipt is reversed with mirror entries, and a new one carries the 8,000 that remain.
		List<Map<String, Object>> receipts = receiptsOf(t, s.attemptId());
		assertThat(receipts).hasSize(2);
		assertThat(receipts.get(0).get("id")).isEqualTo(first);
		assertThat(receipts.get(0).get("status")).isEqualTo("REVERSED");
		assertThat(receipts.get(1).get("status")).isEqualTo("APPLIED");
		assertThat(receipts.get(1).get("amount")).isEqualTo(8_000L);
		assertThat(clearing(entries(t, "RECEIPT", (String) receipts.get(0).get("receipt_no")))).isZero();
		assertThat(clearing(entries(t, "RECEIPT", (String) receipts.get(1).get("receipt_no")))).isEqualTo(8_000);
		Reply owed = invoiceById(t, invoice.id());
		assertThat(owed.text("status")).isEqualTo("PARTIALLY_PAID");
		assertThat(owed.number("paidAmount")).isEqualTo(8_000);
		assertThat(owed.number("openAmount")).isEqualTo(3_000);
		assertReconciled(t);

		// The same request again is answered without doing anything.
		assertThat(ok(cancel(t, s.attemptId(), 3_000L, key)).number("canceledAmount")).isEqualTo(3_000);
		assertThat(s.payment().cancelExecutions.get()).isEqualTo(1);
		assertThat(receiptsOf(t, s.attemptId())).hasSize(2);

		// Twenty copies of one further cancel of 2,000: the gateway returns 2,000 once.
		String second = key();
		List<Reply> replies = race(RACERS, () -> cancel(t, s.attemptId(), 2_000L, second));
		assertThat(count(replies, 200)).as(String.valueOf(replies)).isEqualTo(RACERS);
		assertThat(s.payment().cancelExecutions.get()).isEqualTo(2);
		assertThat(s.payment().balance).isEqualTo(6_000);
		assertThat(attempt(t, s.attemptId()).number("canceledAmount")).isEqualTo(5_000);
		assertThat(sql(t, "SELECT count(*) FROM payment_cancels WHERE tenant_id = ? AND attempt_id = ?", t.id(), s.attemptId())).isEqualTo(2);
		assertThat(sql(t, "SELECT amount FROM receipts WHERE tenant_id = ? AND payment_attempt_id = ? AND reversed_at IS NULL",
				t.id(), s.attemptId())).isEqualTo(6_000);
		assertThat(invoiceById(t, invoice.id()).number("openAmount")).isEqualTo(5_000);

		// The rest is cancelled somewhere else; we hear of it by webhook, twice.
		toss.cancelElsewhere(s.payment(), null);
		String body = toss.webhook(s.payment());
		assertThat(deliver(body)).isEqualTo("PROCESSED");
		assertThat(ok(notifyToss(body)).text("status")).isEqualTo("DUPLICATE");
		// The gateway still calls it partially cancelled (see FakeToss); our status follows the amounts, not that word.
		assertThat(s.payment().status).isEqualTo("PARTIAL_CANCELED");
		Reply gone = attempt(t, s.attemptId());
		assertThat(gone.text("status")).isEqualTo("CANCELED");
		assertThat(gone.number("canceledAmount")).isEqualTo(11_000);
		assertThat(gone.body().get("receiptId").isNull()).isTrue();
		assertThat(receiptsOf(t, s.attemptId())).hasSize(3).allSatisfy(r -> assertThat(r.get("status")).isEqualTo("REVERSED"));
		Reply reopened = invoiceById(t, invoice.id());
		assertThat(reopened.text("status")).isEqualTo("OPEN");
		assertThat(reopened.number("openAmount")).isEqualTo(11_000);
		refused(cancel(t, s.attemptId(), null, key()), 409, "PAYMENT_NOT_CANCELABLE");
		assertReconciled(t);
	}

	@Test
	void webhooksAreVerifiedAndWhatTheySayIsNeverBelieved() {
		Tenant t = tenant();
		Reply invoice = newInvoice(t, 10);
		Started s = started(t, invoice);
		// The payment is authenticated but not confirmed; somebody sends a notification that claims it is done, for 1.
		String forged = "{\"eventType\":\"PAYMENT_STATUS_CHANGED\",\"createdAt\":\"2026-01-01T00:00:00.000000\",\"data\":{\"orderId\":\""
				+ s.orderId() + "\",\"paymentKey\":\"" + s.payment().paymentKey + "\",\"status\":\"DONE\",\"totalAmount\":1,"
				+ "\"lastTransactionKey\":\"" + FakeToss.txKey() + "\"}}";

		// Unsigned, signed with another key, signed for another body, or signed long ago: refused, and not stored.
		refused(notifyToss(forged, null, OffsetDateTime.now()), 401, "INVALID_SIGNATURE");
		refused(notifyToss(forged, "not-the-key", OffsetDateTime.now()), 401, "INVALID_SIGNATURE");
		String time = OffsetDateTime.now().toString();
		refused(call("POST", "/webhooks/toss", null, forged, "tosspayments-webhook-signature",
				"v1:" + sign(webhookKey, forged.replace("\"totalAmount\":1", "\"totalAmount\":2"), time),
				"tosspayments-webhook-transmission-time", time), 401, "INVALID_SIGNATURE");
		refused(notifyToss(forged, webhookKey, OffsetDateTime.now().minusMinutes(10)), 401, "STALE_TIMESTAMP");
		assertThat(tossEvent(eventId(forged))).isNull();

		// Even with a valid signature the body is only a hint. The gateway says the payment is not done, so nothing is booked.
		assertThat(deliver(forged)).isEqualTo("PROCESSED");
		assertThat(attempt(t, s.attemptId()).text("status")).isEqualTo("READY");
		assertThat(receiptsOf(t, s.attemptId())).isEmpty();
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("OPEN");

		// A notification for an attempt the gateway has never heard of is set aside.
		JsonNode idle = created(start(t, invoice.id())).body().get("attempt");
		String ghost = forged.replace(s.orderId(), idle.get("orderId").asString());
		assertThat(deliver(ghost)).isEqualTo("QUARANTINED");
		assertThat((String) tossEvent(eventId(ghost)).get("last_error")).contains("NOT_FOUND_AT_GATEWAY");
		assertThat(ok(call("GET", "/api/payment-attempts/" + idle.get("id").asString(), login(t.accounting()), null)).text("status"))
				.isEqualTo("READY");

		// A notification for an order nobody knows is stored for no tenant, quarantined at once.
		String unknown = forged.replace(s.orderId(), "LG-" + UUID.randomUUID().toString().replace("-", ""));
		assertThat(ok(notifyToss(unknown)).text("status")).isEqualTo("QUARANTINED");
		assertThat(tossEvent(eventId(unknown)).get("status")).isEqualTo("QUARANTINED");
		long unowned = asOwner(db -> db.queryForObject(
				"SELECT count(*) FROM bank_events WHERE source = 'TOSS' AND event_id = ? AND tenant_id IS NULL", Long.class,
				eventId(unknown)));
		assertThat(unowned).isEqualTo(1);
		// Other kinds of notification are acknowledged and ignored.
		assertThat(ok(notifyToss("{\"eventType\":\"DEPOSIT_CALLBACK\",\"orderId\":\"" + s.orderId() + "\"}")).text("status"))
				.isEqualTo("IGNORED");

		// The quarantined notification shows up for a person to look at; the books are untouched by all of this.
		Reply reconciliation = ok(call("GET", "/api/ledger/reconciliation", login(t.accounting()), null));
		assertThat(reconciliation.body().get("bankEvents")).anySatisfy(
				event -> assertThat(event.get("eventId").asString()).isEqualTo(eventId(ghost)));
		assertReconciled(t);
	}

	// --- Settlements --------------------------------------------------------------------------

	@Test
	void settlementRecordsAreComparedWithAttemptsAndCancels() {
		// A tenant of its own, so that the report holds exactly the payments made here.
		Tenant t = newTenant();
		String today = Ledger.today().toString();
		Started matched = paid(t, newInvoice(t, 10));
		ok(cancel(t, matched.attemptId(), 1_000L, key()));
		Started mismatched = paid(t, newInvoice(t, 5));
		Started unsettled = paid(t, newInvoice(t, 2));
		Started foreign = paid(tenant(), newInvoice(tenant(), 1));
		String nobody = "LG-" + UUID.randomUUID().toString().replace("-", "");

		toss.settle(settlement(matched, FakeToss.txKey(), 11_000, 363, today, null));
		toss.settle(settlement(matched, FakeToss.txKey(), -1_000, -33, today,
				(String) matched.payment().cancels.get(0).get("transactionKey")));
		toss.settle(settlement(mismatched, FakeToss.txKey(), 5_000, 165, today, null));
		toss.settle(settlement(foreign, FakeToss.txKey(), 1_100, 36, today, null));
		Map<String, Object> orphan = settlement(matched, FakeToss.txKey(), 777, 25, today, null);
		orphan.put("orderId", nobody);
		toss.settle(orphan);

		refused(call("GET", "/api/payments/settlements?from=" + today + "&to=" + today, login(t.sales()), null), 403, "FORBIDDEN");
		refused(call("GET", "/api/payments/settlements?from=2026-01-01&to=2026-03-01", login(t.accounting()), null), 400,
				"INVALID_REQUEST");
		Reply report = ok(call("GET", "/api/payments/settlements?from=" + today + "&to=" + today, login(t.accounting()), null));
		Map<String, String> results = new LinkedHashMap<>();
		for (JsonNode line : report.body().get("lines")) {
			results.put(line.get("kind").asString() + " " + line.get("orderId").asString(), line.get("result").asString());
		}
		assertThat(results).containsEntry("PAYMENT " + matched.orderId(), "MATCHED")
				.containsEntry("CANCEL " + matched.orderId(), "MATCHED")
				.containsEntry("PAYMENT " + mismatched.orderId(), "AMOUNT_MISMATCH")
				.containsEntry("PAYMENT " + nobody, "MISSING_ON_OUR_SIDE")
				.containsEntry("PAYMENT " + unsettled.orderId(), "MISSING_ON_GATEWAY_SIDE")
				// Another tenant's payment is in the gateway's list, and not in this tenant's report.
				.doesNotContainKey("PAYMENT " + foreign.orderId());
		assertThat(results).hasSize(5);
		assertThat(report.number("matched")).isEqualTo(2);
		assertThat(report.number("amountMismatch")).isEqualTo(1);
		assertThat(report.number("missingOnOurSide")).isEqualTo(1);
		assertThat(report.number("missingOnGatewaySide")).isEqualTo(1);
		// Fees and pay-out as the gateway states them, for the rows shown.
		assertThat(report.number("fees")).isEqualTo(363 - 33 + 165 + 25);
		assertThat(report.number("gatewayAmount")).isEqualTo(11_000 - 1_000 + 5_000 + 777);
		for (JsonNode line : report.body().get("lines")) {
			if (line.get("result").asString().equals("AMOUNT_MISMATCH")) {
				assertThat(line.get("gatewayAmount").asLong()).isEqualTo(5_000);
				assertThat(line.get("ourAmount").asLong()).isEqualTo(5_500);
			}
		}
	}

	/** A settlement record in the documented shape; a cancel record carries a cancel object. */
	Map<String, Object> settlement(Started s, String transactionKey, long amount, long fee, String soldDate, String cancelKey) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("mId", "tvivarepublica");
		row.put("paymentKey", s.payment().paymentKey);
		row.put("transactionKey", cancelKey == null ? transactionKey : cancelKey);
		row.put("orderId", s.orderId());
		row.put("currency", "KRW");
		row.put("method", "카드");
		row.put("amount", amount);
		row.put("interestFee", 0);
		row.put("fees", List.of(Map.of("type", "BASE", "fee", fee)));
		row.put("supplyAmount", amount - fee);
		row.put("vat", 0);
		row.put("payOutAmount", amount - fee);
		row.put("approvedAt", OffsetDateTime.now().toString());
		row.put("soldDate", soldDate);
		row.put("paidOutDate", soldDate);
		if (cancelKey != null) {
			row.put("cancel", Map.of("transactionKey", cancelKey, "cancelAmount", Math.abs(amount), "cancelReason", "test"));
		}
		return row;
	}

	// --- Isolation and what the database refuses ------------------------------------------------

	@Test
	void paymentAttemptsCannotCrossTenantsAndTheDatabaseRefusesWhatTheCodeMustNotDo() {
		Tenant t = tenant();
		Tenant stranger = newTenant();
		Reply invoice = newInvoice(t, 10);
		Started s = paid(t, invoice);
		Started waiting = started(t, newInvoice(t, 1));
		String theirs = login(stranger.accounting());

		// Another tenant can neither see nor move it, and learns nothing from trying.
		refused(call("GET", "/api/payment-attempts/" + s.attemptId(), theirs, null), 404, "PAYMENT_ATTEMPT_NOT_FOUND");
		assertThat(ok(call("GET", "/api/invoices/" + invoice.id() + "/payment-attempts", theirs, null)).body()).isEmpty();
		refused(call("POST", "/api/invoices/" + invoice.id() + "/payment-attempts", theirs, null), 404, "INVOICE_NOT_FOUND");
		refused(call("POST", "/api/payment-attempts/" + s.attemptId() + "/cancel", theirs, "{\"reason\":\"x\"}", "Idempotency-Key", key()),
				404, "PAYMENT_ATTEMPT_NOT_FOUND");
		refused(call("POST", "/api/payments/confirm", theirs, "{\"paymentKey\":\"" + waiting.payment().paymentKey + "\",\"orderId\":\""
				+ waiting.orderId() + "\",\"amount\":" + waiting.amount() + "}"), 404, "PAYMENT_ATTEMPT_NOT_FOUND");
		assertThat(waiting.payment().confirmCalls.get()).isZero();
		assertThat(s.payment().cancelExecutions.get()).isZero();

		// Without a scope the new tables are empty; with one, a row for another tenant cannot be written.
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Long.class)).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_cancels", Long.class)).isZero();
		assertThat(sql(stranger, "SELECT count(*) FROM payment_attempts")).isZero();
		UUID admin = userId(t.admin());
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("""
				INSERT INTO payment_attempts (tenant_id, gateway, invoice_id, order_id, order_name, amount, currency, status, created_by)
				VALUES (?, 'TOSS', ?, ?, 'x', 1, 'KRW', 'READY', ?)""", stranger.id(), invoice.id(), "LG-" + key(), admin)))
				.rootCause().hasMessageContaining("row-level security");

		// What an attempt is for cannot be changed afterwards, and nothing is ever deleted.
		for (String statement : List.of("UPDATE payment_attempts SET amount = 1", "UPDATE payment_attempts SET order_id = 'LG-000000'",
				"UPDATE payment_attempts SET invoice_id = gen_random_uuid()", "UPDATE payment_attempts SET currency = 'USD'",
				"DELETE FROM payment_attempts", "UPDATE payment_cancels SET amount = 1", "DELETE FROM payment_cancels")) {
			assertThatThrownBy(() -> scoped(t, () -> jdbc.update(statement))).as(statement).rootCause()
					.hasMessageContaining("permission denied");
		}
		// A status that contradicts the figures is refused by the table itself.
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("UPDATE payment_attempts SET status = 'CANCELED' WHERE id = ?",
				s.attemptId()))).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("UPDATE payment_attempts SET status = 'DONE' WHERE id = ?",
				waiting.attemptId()))).isInstanceOf(DataAccessException.class);

		// A receipt has exactly one source: neither none nor two.
		String receipt = """
				INSERT INTO receipts (tenant_id, receipt_no, bank_event_id, bank_account_id, payment_attempt_id, receipt_date,
				    value_date, amount, applied_amount, status, created_by)
				VALUES (?, ?, ?, ?, ?, CURRENT_DATE, CURRENT_DATE, 100, 0, 'UNMATCHED', ?)""";
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(receipt, t.id(), unique("RC"), null, null, null, admin)))
				.rootCause().hasMessageContaining("receipts_one_source_check");
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(receipt, t.id(), unique("RC"), 1L, UUID.randomUUID(), s.attemptId(), admin)))
				.rootCause().hasMessageContaining("receipts_one_source_check");
		// And one payment has one standing receipt: a second one for the same attempt is refused.
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(receipt, t.id(), unique("RC"), null, null, s.attemptId(), admin)))
				.rootCause().hasMessageContaining("receipts_live_payment_attempt_idx");
		assertThat(receiptsOf(t, s.attemptId())).hasSize(1);
		assertReconciled(t);
	}
}
