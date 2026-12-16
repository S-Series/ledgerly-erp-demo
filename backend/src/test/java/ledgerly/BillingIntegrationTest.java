package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import ledgerly.bank.BankSignature;
import ledgerly.ledger.Ledger;
import ledgerly.platform.SystemActor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;

/**
 * Invoices, the ledger, bank notifications, receipts and period close, against a real PostgreSQL.
 * The races are in {@link BillingConcurrencyIntegrationTest}; this class walks the rules one by one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BillingIntegrationTest extends BillingTestSupport {
	private static Tenant shared;

	/** The tenant of this class; every test makes its own customer, warehouse and items in it. */
	synchronized Tenant tenant() {
		if (shared == null) {
			shared = newTenant();
		}
		return shared;
	}

	long sql(Tenant tenant, String sql, Object... args) {
		return scoped(tenant, () -> jdbc.queryForObject(sql, Long.class, args));
	}

	// --- The whole path -----------------------------------------------------------------------

	@Test
	void anOrderIsInvoicedTwiceAndCollectedInTwoPayments() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 15); // 3 units: subtotal 45, tax 4.5 rounded half up to 5
		receive(world, item, 3);
		Reply order = submittedOrder(world, item, 3);
		assertThat(order.number("tax")).isEqualTo(5);

		refused(invoice(world, order.id(), key(), null), 409, "NOTHING_TO_INVOICE");
		ship(world, order.id(), 1);
		String firstKey = key();
		Reply first = created(invoice(world, order.id(), firstKey, null));
		assertThat(List.of(first.number("subtotal"), first.number("tax"), first.number("total"))).containsExactly(15L, 2L, 17L);
		assertThat(first.text("status")).isEqualTo("OPEN");
		assertThat(first.text("invoiceDate")).isEqualTo(Ledger.today().toString());

		// The same key returns the same invoice; the same key for something else is refused; no key is refused.
		Reply replay = ok(invoice(world, order.id(), firstKey, null));
		assertThat(replay.id()).isEqualTo(first.id());
		refused(invoice(world, order.id(), firstKey, Ledger.today()), 409, "IDEMPOTENCY_CONFLICT");
		refused(call("POST", "/api/orders/" + order.id() + "/invoices", login(t.accounting()), null), 400, "IDEMPOTENCY_KEY_REQUIRED");
		refused(invoice(world, order.id(), key(), Ledger.today().plusDays(1)), 400, "INVALID_REQUEST");
		refused(invoice(world, order.id(), key(), null), 409, "NOTHING_TO_INVOICE");

		ship(world, order.id(), 2);
		Reply second = invoice(world, order.id());
		assertThat(List.of(second.number("subtotal"), second.number("tax"), second.number("total"))).containsExactly(30L, 3L, 33L);
		assertThat(first.number("tax") + second.number("tax")).as("invoice taxes add up to the order's tax").isEqualTo(order.number("tax"));
		assertThat(first.number("total") + second.number("total")).isEqualTo(order.number("total"));

		// Partial payment, then the rest.
		Reply partial = bookedDeposit(t, 10, first.text("invoiceNo"));
		assertThat(partial.text("status")).isEqualTo("APPLIED");
		assertThat(partial.text("customerId")).isEqualTo(world.customerId().toString());
		Reply afterPartial = invoiceById(t, first.id());
		assertThat(afterPartial.text("status")).isEqualTo("PARTIALLY_PAID");
		assertThat(afterPartial.number("openAmount")).isEqualTo(7);
		bookedDeposit(t, 7, "rest of " + first.text("invoiceNo"));
		Reply paid = invoiceById(t, first.id());
		assertThat(paid.text("status")).isEqualTo("PAID");
		assertThat(paid.number("paidAmount")).isEqualTo(17);
		assertThat(paid.body().get("applications")).hasSize(2);
		Reply other = bookedDeposit(t, 33, "payment for " + second.text("invoiceNo").toLowerCase() + ", thanks");
		assertThat(invoiceById(t, second.id()).text("status")).isEqualTo("PAID");

		// Every entry balances and says what happened.
		List<JsonNode> invoiceEntries = entries(t, "INVOICE", first.text("invoiceNo"));
		assertThat(invoiceEntries).hasSize(1);
		assertBalanced(invoiceEntries);
		assertThat(movement(invoiceEntries.get(0), Ledger.RECEIVABLE)).isEqualTo(17);
		assertThat(movement(invoiceEntries.get(0), Ledger.REVENUE)).isEqualTo(-15);
		assertThat(movement(invoiceEntries.get(0), Ledger.VAT_PAYABLE)).isEqualTo(-2);
		List<JsonNode> receiptEntries = entries(t, "RECEIPT", partial.text("receiptNo"));
		assertThat(receiptEntries).hasSize(1);
		assertBalanced(receiptEntries);
		assertThat(movement(receiptEntries.get(0), Ledger.CASH)).isEqualTo(10);
		assertThat(movement(receiptEntries.get(0), Ledger.RECEIVABLE)).isEqualTo(-10);
		assertBalanced(entries(t, "INVOICE", second.text("invoiceNo")));
		assertBalanced(entries(t, "RECEIPT", other.text("receiptNo")));

		// The receipt was booked by the system actor, in the tenant's scope, and is audited as such.
		assertThat(receiptEntries.get(0).get("createdBy").asString()).isEqualTo(SystemActor.ID.toString());
		assertThat(receiptEntries.get(0).get("createdByName").asString()).isEqualTo("시스템");
		assertThat(scoped(t, () -> jdbc.queryForObject("""
				SELECT actor_user_id FROM audit_log WHERE tenant_id = ? AND target_type = 'RECEIPT' AND target_id = ?
				  AND action = 'RECEIPT_POSTED'""", UUID.class, t.id(), partial.text("id")))).isEqualTo(SystemActor.ID);

		// The order's timeline shows both invoices; the invoice list finds them by order.
		List<String> actions = new ArrayList<>();
		ok(call("GET", "/api/orders/" + order.id() + "/timeline", login(t.sales()), null)).body()
				.forEach(entry -> actions.add(entry.get("action").asString()));
		assertThat(actions).filteredOn("ORDER_INVOICED"::equals).hasSize(2);
		assertThat(ok(call("GET", "/api/invoices?orderId=" + order.id(), login(t.sales()), null)).body().get("items")).hasSize(2);
		assertReconciled(t);
	}

	@Test
	void threePartialInvoicesCarryExactlyTheOrdersTax() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 15);
		receive(world, item, 3);
		Reply order = submittedOrder(world, item, 3);
		List<Long> taxes = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			ship(world, order.id(), 1);
			taxes.add(invoice(world, order.id()).number("tax"));
		}
		// Each invoice alone would round 1.5 up to 2 and the three would carry 6. The order's tax is 5.
		assertThat(taxes).containsExactly(2L, 1L, 2L);
		assertThat(taxes.stream().mapToLong(Long::longValue).sum()).isEqualTo(order.number("tax"));
	}

	// --- What the database itself refuses -------------------------------------------------------

	@Test
	void theDatabaseRefusesUnbalancedEntriesAndRewritingPostedRows() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		Reply invoice = invoice(world, shippedOrder(world, item, 2));
		Reply receipt = bookedDeposit(t, 500, invoice.text("invoiceNo"));
		UUID admin = userId(t.admin());
		String entry = """
				INSERT INTO journal_entries (tenant_id, entry_date, description, source_type, source_id, created_by)
				VALUES (?, CURRENT_DATE, 'direct', 'INVOICE', 'DIRECT', ?) RETURNING id""";
		String line = "INSERT INTO journal_lines (tenant_id, entry_id, line_no, account_code, debit, credit) VALUES (?, ?, ?, ?, ?, ?)";

		// Debits and credits differ: refused when the transaction tries to commit.
		assertThatThrownBy(() -> scoped(t, () -> {
			long id = jdbc.queryForObject(entry, Long.class, t.id(), admin);
			jdbc.update(line, t.id(), id, 1, Ledger.CASH, 100, 0);
			jdbc.update(line, t.id(), id, 2, Ledger.REVENUE, 0, 90);
			return null;
		})).rootCause().hasMessageContaining("UNBALANCED_ENTRY");
		// An entry without lines, and one with a single line.
		assertThatThrownBy(() -> scoped(t, () -> jdbc.queryForObject(entry, Long.class, t.id(), admin)))
				.rootCause().hasMessageContaining("UNBALANCED_ENTRY");
		// A line slipped into an entry that was posted long ago.
		long posted = entries(t, "INVOICE", invoice.text("invoiceNo")).get(0).get("id").asLong();
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(line, t.id(), posted, 99, Ledger.CASH, 5, 0)))
				.rootCause().hasMessageContaining("UNBALANCED_ENTRY");
		// A line with both sides, or with none.
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(line, t.id(), posted, 98, Ledger.CASH, 5, 5)))
				.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(line, t.id(), posted, 98, Ledger.CASH, 0, 0)))
				.isInstanceOf(DataAccessException.class);
		// A balanced entry passes the same check; it is rolled back here so the books stay as they were.
		scoped(t, () -> {
			long id = jdbc.queryForObject(entry, Long.class, t.id(), admin);
			jdbc.update(line, t.id(), id, 1, Ledger.CASH, 100, 0);
			jdbc.update(line, t.id(), id, 2, Ledger.REVENUE, 0, 100);
			jdbc.execute("SET CONSTRAINTS ALL IMMEDIATE");
			throw new Rollback();
		}, Rollback.class);
		assertThat(sql(t, "SELECT count(*) FROM journal_entries WHERE tenant_id = ? AND source_id = 'DIRECT'", t.id())).isZero();

		// Posted rows cannot be rewritten or removed by the application's role.
		for (String statement : List.of(
				"UPDATE journal_entries SET description = 'x'", "DELETE FROM journal_entries",
				"UPDATE journal_lines SET debit = 1", "DELETE FROM journal_lines",
				"UPDATE invoices SET total = 1", "UPDATE invoices SET invoice_date = CURRENT_DATE", "DELETE FROM invoices",
				"UPDATE invoice_lines SET quantity = 1", "DELETE FROM invoice_lines",
				"UPDATE receipts SET amount = 1", "UPDATE receipts SET receipt_date = CURRENT_DATE", "DELETE FROM receipts",
				"UPDATE receipt_applications SET amount = 1", "DELETE FROM receipt_applications",
				"UPDATE credit_notes SET total = 1", "DELETE FROM credit_notes", "DELETE FROM credit_note_lines",
				"UPDATE bank_events SET status = 'PROCESSED'", "DELETE FROM bank_events",
				"INSERT INTO bank_events (source, event_id, payload, payload_hash, signature_valid, status) VALUES ('X', 'X', '{}', 'x', true, 'RECEIVED')",
				"UPDATE fiscal_periods SET status = 'OPEN'", "DELETE FROM fiscal_periods",
				"UPDATE accounts SET name = 'x'", "DELETE FROM accounts", "DELETE FROM bank_accounts")) {
			assertThatThrownBy(() -> scoped(t, () -> jdbc.update(statement))).as(statement)
					.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
		}
		// The two figures of an invoice that may change are still held by its constraints.
		UUID invoiceId = invoice.id();
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("UPDATE invoices SET paid_amount = total + 1 WHERE id = ?", invoiceId)))
				.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("UPDATE invoices SET status = 'PAID' WHERE id = ?", invoiceId)))
				.isInstanceOf(DataAccessException.class);
		UUID receiptId = receipt.id();
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("UPDATE receipts SET applied_amount = amount + 1 WHERE id = ?", receiptId)))
				.isInstanceOf(DataAccessException.class);
		// More invoiced than shipped is refused on the order line itself.
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(
				"UPDATE sales_order_lines SET invoiced_qty = shipped_qty + 1 WHERE tenant_id = ? AND item_id = ?", t.id(), item)))
				.isInstanceOf(DataAccessException.class);
		assertReconciled(t);
	}

	private static final class Rollback extends RuntimeException {}

	/** Runs the work in a scoped transaction and expects it to end with {@code expected}, which rolls it back. */
	<E extends RuntimeException> void scoped(Tenant tenant, Supplier<Void> work, Class<E> expected) {
		assertThatThrownBy(() -> scoped(tenant, work)).isInstanceOf(expected);
	}

	// --- The webhook --------------------------------------------------------------------------

	@Test
	void aBadSignatureOrAStaleTimestampIsRejectedAndNothingIsStored() {
		Tenant t = tenant();
		String secret = settings.secret().orElseThrow();
		String now = String.valueOf(Instant.now().getEpochSecond());
		List<String> eventIds = new ArrayList<>();
		Supplier<String> body = () -> {
			eventIds.add(unique("EV"));
			return depositBody(eventIds.get(eventIds.size() - 1), t.accountNo(), 1_000, null, Ledger.today());
		};

		String unsigned = body.get();
		refused(notify(unsigned, now, null), 401, "INVALID_SIGNATURE");
		refused(notify(unsigned, null, BankSignature.sign(secret, now, unsigned.getBytes(StandardCharsets.UTF_8))), 401, "INVALID_SIGNATURE");
		String wrongSecret = body.get();
		refused(notify(wrongSecret, now, BankSignature.sign("not the secret", now, wrongSecret.getBytes(StandardCharsets.UTF_8))),
				401, "INVALID_SIGNATURE");
		// Signed, then changed on the way.
		String original = body.get();
		String signature = BankSignature.sign(secret, now, original.getBytes(StandardCharsets.UTF_8));
		refused(notify(original.replace("\"amount\":1000", "\"amount\":9000"), now, signature), 401, "INVALID_SIGNATURE");
		// A genuine notification replayed with a fresh timestamp: the timestamp is part of what was signed.
		refused(notify(original, String.valueOf(Instant.now().getEpochSecond() + 5), signature), 401, "INVALID_SIGNATURE");
		// Correctly signed, but old (or from the future).
		for (long offset : List.of(-601L, 601L)) {
			String stale = body.get();
			String sentAt = String.valueOf(Instant.now().getEpochSecond() + offset);
			refused(notify(stale, sentAt, BankSignature.sign(secret, sentAt, stale.getBytes(StandardCharsets.UTF_8))), 401, "STALE_TIMESTAMP");
		}
		// Correctly signed, but not something that can be filed.
		refused(notify("this is not json"), 400, "INVALID_PAYLOAD");
		refused(notify("{\"accountNo\":\"" + t.accountNo() + "\",\"amount\":1}"), 400, "INVALID_PAYLOAD");

		for (String eventId : eventIds) {
			assertThat(eventStatus(eventId)).as(eventId).isNull();
		}
		// The same body, properly signed, is accepted.
		assertThat(ok(notify(original)).text("status")).isEqualTo("STORED");
		assertThat(awaitEvent(eventIds.get(2))).isEqualTo("PROCESSED");
	}

	@Test
	void theSameEventWithADifferentAmountIsQuarantinedAndNothingIsPosted() {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 10));
		String eventId = unique("EV");
		String original = depositBody(eventId, t.accountNo(), 11_000, invoice.text("invoiceNo"), Ledger.today());
		String altered = depositBody(eventId, t.accountNo(), 1_100, invoice.text("invoiceNo"), Ledger.today());

		// Keeps any worker from booking the first copy before the second one arrives.
		Runnable heal = worker.injectFault(payload -> {
			if (payload.contains(eventId)) {
				throw new IllegalStateException("held back by the test");
			}
		});
		try {
			assertThat(ok(notify(original)).text("status")).isEqualTo("STORED");
			assertThat(ok(notify(altered)).text("status")).isEqualTo("CONFLICT");
		} finally {
			heal.run();
		}
		for (int i = 0; i < 3; i++) {
			worker.runOnce();
		}
		Map<String, Object> status = eventStatus(eventId);
		assertThat(status.get("status")).isEqualTo("QUARANTINED");
		assertThat(status.get("last_error")).isEqualTo("CONFLICTING_DUPLICATE");
		assertThat(status.get("conflicting")).isEqualTo(true);
		// Even the original, sent again, does not bring it back.
		assertThat(ok(notify(original)).text("status")).isEqualTo("DUPLICATE");
		worker.runOnce();
		assertThat(eventStatus(eventId).get("status")).isEqualTo("QUARANTINED");
		assertThat(receiptIds(t, eventId)).isEmpty();
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("OPEN");
		// Both versions are kept for whoever has to sort it out.
		assertThat(scoped(t, () -> jdbc.queryForMap("SELECT payload, conflict_payload FROM bank_events WHERE event_id = ?", eventId)))
				.containsEntry("payload", original).containsEntry("conflict_payload", altered);
		assertThat(problemEvents(t)).contains(eventId);

		// If the different copy arrives after the first was booked, the receipt stands and the conflict is flagged.
		String lateId = unique("EV");
		assertThat(ok(notify(depositBody(lateId, t.accountNo(), 2_000, invoice.text("invoiceNo"), Ledger.today()))).text("status"))
				.isEqualTo("STORED");
		assertThat(awaitEvent(lateId)).isEqualTo("PROCESSED");
		assertThat(ok(notify(depositBody(lateId, t.accountNo(), 3_000, invoice.text("invoiceNo"), Ledger.today()))).text("status"))
				.isEqualTo("CONFLICT");
		worker.runOnce();
		assertThat(eventStatus(lateId)).containsEntry("status", "PROCESSED").containsEntry("conflicting", true);
		assertThat(receiptIds(t, lateId)).hasSize(1);
		assertThat(invoiceById(t, invoice.id()).number("paidAmount")).isEqualTo(2_000);
		assertThat(problemEvents(t)).contains(lateId);
		assertReconciled(t);
	}

	List<String> problemEvents(Tenant tenant) {
		List<String> ids = new ArrayList<>();
		ok(call("GET", "/api/ledger/reconciliation", login(tenant.accounting()), null)).body().get("bankEvents")
				.forEach(event -> ids.add(event.get("eventId").asString()));
		return ids;
	}

	@Test
	void aFailedBookingIsRetriedAndPostedExactlyOnce() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 1));
		String eventId = unique("EV");
		Runnable heal = worker.injectFault(payload -> {
			if (payload.contains(eventId)) {
				throw new IllegalStateException("injected failure");
			}
		});
		try {
			assertThat(ok(notify(depositBody(eventId, t.accountNo(), 1_100, invoice.text("invoiceNo"), Ledger.today()))).text("status"))
					.isEqualTo("STORED");
			// The notification is safe in the inbox although booking it fails.
			Map<String, Object> status = awaitFailure(eventId);
			assertThat(((Number) status.get("attempts")).intValue()).isPositive();
			assertThat((String) status.get("last_error")).contains("injected failure");
			assertThat((String) status.get("status")).isIn("RECEIVED", "PROCESSING");
			assertThat(receiptIds(t, eventId)).isEmpty();
			assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("OPEN");
		} finally {
			heal.run();
		}

		assertThat(awaitEvent(eventId)).isEqualTo("PROCESSED");
		Map<String, Object> done = eventStatus(eventId);
		assertThat(((Number) done.get("attempts")).intValue()).isGreaterThanOrEqualTo(2);
		assertThat(done.get("last_error")).isNull();
		List<UUID> receipts = receiptIds(t, eventId);
		assertThat(receipts).hasSize(1);
		assertThat(entries(t, "RECEIPT", receipt(t, receipts.get(0)).text("receiptNo"))).hasSize(1);
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");
		// Later runs find nothing left to do.
		worker.runOnce();
		assertThat(receiptIds(t, eventId)).hasSize(1);
		assertReconciled(t);
	}

	@Test
	void anExpiredLeaseLetsAnotherWorkerTakeOverWithoutPostingTwice() {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 1));
		String eventId = unique("EV");
		String body = depositBody(eventId, t.accountNo(), 1_100, invoice.text("invoiceNo"), Ledger.today());
		// A worker claimed the event and then died: the event is PROCESSING under a lease nobody will finish.
		long id = asOwner(db -> db.queryForObject("""
				INSERT INTO bank_events (source, event_id, payload, payload_hash, signature_valid, account_no, tenant_id, status,
				    attempts, lease_owner, lease_expires_at)
				VALUES (?, ?, ?, ?, true, ?, ?, 'PROCESSING', 1, 'dead-worker', now() + interval '2 seconds') RETURNING id""",
				Long.class, SOURCE, eventId, body, BankSignature.sha256(body.getBytes(StandardCharsets.UTF_8)), t.accountNo(), t.id()));
		// Nobody but the lease holder can finish it.
		assertThat(jdbc.queryForObject("SELECT bank_event_finish(?, 'somebody-else')", Boolean.class, id)).isFalse();

		// Once the lease has run out, a live worker takes the event over and books it.
		assertThat(awaitEvent(eventId)).isEqualTo("PROCESSED");
		assertThat(((Number) eventStatus(eventId).get("attempts")).intValue()).isEqualTo(2);
		assertThat(receiptIds(t, eventId)).hasSize(1);
		// The dead worker comes back to life and tries to finish what it had started: too late, on every path.
		assertThat(jdbc.queryForObject("SELECT bank_event_finish(?, 'dead-worker')", Boolean.class, id)).isFalse();
		assertThat(jdbc.queryForObject("SELECT bank_event_release(?, 'dead-worker', 'RECEIVED', 'late', 0)", Boolean.class, id)).isFalse();
		worker.runOnce();
		assertThat(eventStatus(eventId).get("status")).isEqualTo("PROCESSED");
		assertThat(receiptIds(t, eventId)).hasSize(1);
		assertThat(invoiceById(t, invoice.id()).number("paidAmount")).isEqualTo(1_100);
		// The receipt's own unique key on the event is the last line of defence.
		UUID receiptId = receiptIds(t, eventId).get(0);
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update("""
				INSERT INTO receipts (tenant_id, receipt_no, bank_event_id, bank_account_id, receipt_date, value_date, amount, status, created_by)
				SELECT tenant_id, 'DUP-' || receipt_no, bank_event_id, bank_account_id, receipt_date, value_date, amount, 'UNMATCHED', ?
				FROM receipts WHERE id = ?""", userId(t.admin()), receiptId))).isInstanceOf(DataAccessException.class);
		assertReconciled(t);
	}

	// --- Matching -----------------------------------------------------------------------------

	@Test
	void overpaymentUnderpaymentUnknownReferenceUnknownAccountAndManualMatch() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, 21);
		Reply first = invoice(world, shipOrder(world, item, 10)); // 11,000
		Reply second = invoice(world, shipOrder(world, item, 10)); // 11,000
		World stranger = new World(t, newCustomer(t), world.warehouseId());
		Reply foreign = invoice(stranger, shipOrder(stranger, item, 1)); // 1,100, another customer

		// Less than the invoice: partially paid.
		Reply under = bookedDeposit(t, 4_000, first.text("invoiceNo"));
		assertThat(under.text("status")).isEqualTo("APPLIED");
		assertThat(invoiceById(t, first.id()).text("status")).isEqualTo("PARTIALLY_PAID");
		// More than what is open: the invoice is paid and the rest stays with the customer.
		Reply over = bookedDeposit(t, 9_000, first.text("invoiceNo"));
		assertThat(over.text("status")).isEqualTo("PARTIALLY_APPLIED");
		assertThat(List.of(over.number("appliedAmount"), over.number("unappliedAmount"))).containsExactly(7_000L, 2_000L);
		assertThat(invoiceById(t, first.id()).text("status")).isEqualTo("PAID");
		List<JsonNode> overEntries = entries(t, "RECEIPT", over.text("receiptNo"));
		assertThat(movement(overEntries.get(0), Ledger.CASH)).isEqualTo(9_000);
		assertThat(movement(overEntries.get(0), Ledger.RECEIVABLE)).isEqualTo(-7_000);
		assertThat(movement(overEntries.get(0), Ledger.ADVANCES)).isEqualTo(-2_000);
		// A reference nobody knows, and no reference at all.
		Reply unknown = bookedDeposit(t, 5_000, "IV-1999-000001 thanks");
		assertThat(unknown.text("status")).isEqualTo("UNMATCHED");
		assertThat(unknown.body().get("customerId").isNull()).isTrue();
		Reply blank = bookedDeposit(t, 1_000, null);
		assertThat(blank.text("status")).isEqualTo("UNMATCHED");

		// The queue for manual matching holds what still has money left, and nothing else.
		List<String> queue = new ArrayList<>();
		ok(call("GET", "/api/receipts?unapplied=true&limit=200", login(t.accounting()), null)).body().get("items")
				.forEach(r -> queue.add(r.get("id").asString()));
		assertThat(queue).contains(over.text("id"), unknown.text("id"), blank.text("id")).doesNotContain(under.text("id"));

		// Manual match, idempotent by key.
		String key = key();
		Reply applied = created(apply(t, unknown.id(), second.id(), 3_000, key));
		assertThat(applied.text("status")).isEqualTo("PARTIALLY_APPLIED");
		assertThat(applied.text("customerId")).isEqualTo(world.customerId().toString());
		assertThat(ok(apply(t, unknown.id(), second.id(), 3_000, key)).number("appliedAmount")).isEqualTo(3_000);
		refused(apply(t, unknown.id(), second.id(), 2_000, key), 409, "IDEMPOTENCY_CONFLICT");
		assertThat(invoiceById(t, second.id()).number("paidAmount")).isEqualTo(3_000);
		List<JsonNode> manualEntries = entries(t, "RECEIPT", unknown.text("receiptNo"));
		assertThat(manualEntries).hasSize(2);
		assertBalanced(manualEntries);
		assertThat(movement(manualEntries.get(1), Ledger.ADVANCES)).isEqualTo(3_000);
		assertThat(movement(manualEntries.get(1), Ledger.RECEIVABLE)).isEqualTo(-3_000);

		// The limits: what the receipt has left, what the invoice still owes, and whose money it is.
		refused(apply(t, unknown.id(), second.id(), 3_000, key()), 409, "EXCEEDS_UNAPPLIED");
		refused(apply(t, unknown.id(), foreign.id(), 1_000, key()), 409, "CUSTOMER_MISMATCH");
		refused(apply(t, under.id(), second.id(), 1, key()), 409, "EXCEEDS_UNAPPLIED");
		Reply large = bookedDeposit(t, 50_000, null);
		refused(apply(t, large.id(), second.id(), 8_001, key()), 409, "EXCEEDS_OPEN_AMOUNT");
		refused(call("POST", "/api/receipts/" + large.id() + "/applications", login(t.accounting()),
				"{\"invoiceId\":\"" + second.id() + "\",\"amount\":1}"), 400, "IDEMPOTENCY_KEY_REQUIRED");
		refused(apply(t, large.id(), second.id(), 0, key()), 400, "INVALID_REQUEST");
		refused(apply(t, large.id(), UUID.randomUUID(), 1, key()), 404, "INVOICE_NOT_FOUND");
		refused(apply(t, UUID.randomUUID(), second.id(), 1, key()), 404, "RECEIPT_NOT_FOUND");
		// Credit left over from the overpayment pays another invoice of the same customer.
		assertThat(created(apply(t, over.id(), second.id(), 2_000, key())).text("status")).isEqualTo("APPLIED");
		assertThat(created(apply(t, blank.id(), foreign.id(), 1_000, key())).text("customerId")).isEqualTo(stranger.customerId().toString());
		assertThat(invoiceById(t, foreign.id()).text("status")).isEqualTo("PARTIALLY_PAID");

		// An account nobody owns: stored, set aside, booked nowhere.
		String orphan = unique("EV");
		assertThat(ok(notify(depositBody(orphan, "000-000-" + orphan.substring(3).replaceAll("[^0-9]", "0"), 1_000, null, Ledger.today())))
				.text("status")).isEqualTo("QUARANTINED");
		worker.runOnce();
		assertThat(eventStatus(orphan)).containsEntry("status", "QUARANTINED").containsEntry("last_error", "UNKNOWN_ACCOUNT");
		// Content no retry can fix: set aside on the first attempt.
		String negative = unique("EV");
		ok(notify(depositBody(negative, t.accountNo(), -5, null, Ledger.today())));
		assertThat(awaitEvent(negative)).isEqualTo("QUARANTINED");
		assertThat((String) eventStatus(negative).get("last_error")).contains("INVALID_PAYLOAD");
		String dollars = unique("EV");
		ok(notify(depositBody(dollars, t.accountNo(), 100, null, Ledger.today()).replace("KRW", "USD")));
		assertThat(awaitEvent(dollars)).isEqualTo("QUARANTINED");
		assertThat((String) eventStatus(dollars).get("last_error")).contains("CURRENCY_MISMATCH");
		assertThat(receiptIds(t, negative)).isEmpty();
		assertThat(receiptIds(t, dollars)).isEmpty();
		assertThat(problemEvents(t)).contains(negative, dollars);
		assertReconciled(t);
	}

	// --- Credit notes and reversal ------------------------------------------------------------

	@Test
	void aVoidAndAReturnAfterInvoicingPostCreditNotesAndReleasePaidMoney() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, 15);
		Reply order = submittedOrder(world, item, 10);
		Reply shipment = ship(world, order.id(), 10);
		Reply invoice = invoice(world, order.id()); // 10,000 + 1,000
		Reply receipt = bookedDeposit(t, 11_000, invoice.text("invoiceNo"));
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");

		// Three paid units come back: a credit note, and the money for them returns to the customer's credit.
		String returnKey = key();
		created(returnGoods(world, shipment, 3, returnKey));
		Reply credited = invoiceById(t, invoice.id());
		assertThat(List.of(credited.number("total"), credited.number("paidAmount"), credited.number("creditedAmount"),
				credited.number("openAmount"))).containsExactly(11_000L, 7_700L, 3_300L, 0L);
		assertThat(credited.text("status")).isEqualTo("PAID");
		JsonNode note = credited.body().get("creditNotes").get(0);
		assertThat(note.get("kind").asString()).isEqualTo("RETURN");
		assertThat(List.of(note.get("subtotal").asLong(), note.get("tax").asLong(), note.get("total").asLong()))
				.containsExactly(3_000L, 300L, 3_300L);
		assertThat(note.get("returnNo").asString()).contains("-RT-");
		List<JsonNode> creditEntries = entries(t, "CREDIT_NOTE", note.get("creditNo").asString());
		assertThat(creditEntries).hasSize(1);
		assertBalanced(creditEntries);
		assertThat(movement(creditEntries.get(0), Ledger.SALES_RETURNS)).isEqualTo(3_000);
		assertThat(movement(creditEntries.get(0), Ledger.VAT_PAYABLE)).isEqualTo(300);
		assertThat(movement(creditEntries.get(0), Ledger.RECEIVABLE)).isEqualTo(-3_300);
		Reply released = receipt(t, receipt.id());
		assertThat(List.of(released.number("appliedAmount"), released.number("unappliedAmount"))).containsExactly(7_700L, 3_300L);
		assertThat(released.text("status")).isEqualTo("PARTIALLY_APPLIED");
		List<JsonNode> receiptEntries = entries(t, "RECEIPT", receipt.text("receiptNo"));
		assertThat(receiptEntries).hasSize(2);
		assertThat(movement(receiptEntries.get(1), Ledger.RECEIVABLE)).isEqualTo(3_300);
		assertThat(movement(receiptEntries.get(1), Ledger.ADVANCES)).isEqualTo(-3_300);
		// The same return sent again posts nothing new.
		ok(returnGoods(world, shipment, 3, returnKey));
		assertThat(invoiceById(t, invoice.id()).body().get("creditNotes")).hasSize(1);

		// Voiding credits the rest. The invoice's own figures and entry stay as they were posted.
		refused(call("POST", "/api/invoices/" + invoice.id() + "/void", login(t.accounting()), "{}"), 400, "INVALID_REQUEST");
		Reply voided = ok(call("POST", "/api/invoices/" + invoice.id() + "/void", login(t.accounting()), "{\"reason\":\"billed to the wrong entity\"}"));
		assertThat(voided.text("status")).isEqualTo("VOID");
		assertThat(List.of(voided.number("subtotal"), voided.number("tax"), voided.number("total"), voided.number("paidAmount"),
				voided.number("creditedAmount"))).containsExactly(10_000L, 1_000L, 11_000L, 0L, 11_000L);
		assertThat(voided.body().get("creditNotes")).hasSize(2);
		assertThat(voided.body().get("creditNotes").get(1).get("kind").asString()).isEqualTo("VOID");
		assertThat(voided.body().get("creditNotes").get(1).get("total").asLong()).isEqualTo(7_700);
		refused(call("POST", "/api/invoices/" + invoice.id() + "/void", login(t.accounting()), "{\"reason\":\"again\"}"), 409, "INVOICE_ALREADY_VOID");
		List<JsonNode> invoiceEntries = entries(t, "INVOICE", invoice.text("invoiceNo"));
		assertThat(invoiceEntries).hasSize(1);
		assertThat(invoiceEntries.get(0).get("reversedByEntryId").isNull()).isTrue();
		assertThat(movement(invoiceEntries.get(0), Ledger.RECEIVABLE)).isEqualTo(11_000);
		Reply free = receipt(t, receipt.id());
		assertThat(List.of(free.number("appliedAmount"), free.number("unappliedAmount"))).containsExactly(0L, 11_000L);
		assertThat(free.text("status")).isEqualTo("UNMATCHED");
		assertThat(free.text("customerId")).isEqualTo(world.customerId().toString());

		// The seven units still with the customer can be invoiced again, with exactly the remaining tax.
		assertThat(scoped(t, () -> jdbc.queryForMap(
				"SELECT invoiced_qty, credited_qty, returned_qty FROM sales_order_lines WHERE tenant_id = ? AND order_id = ?", t.id(), order.id())))
				.containsEntry("invoiced_qty", 3L).containsEntry("credited_qty", 3L).containsEntry("returned_qty", 3L);
		Reply again = invoice(world, order.id());
		assertThat(List.of(again.number("subtotal"), again.number("tax"), again.number("total"))).containsExactly(7_000L, 700L, 7_700L);
		assertThat(created(apply(t, receipt.id(), again.id(), 7_700, key())).number("unappliedAmount")).isEqualTo(3_300);
		assertThat(invoiceById(t, again.id()).text("status")).isEqualTo("PAID");

		// Goods that come back before they were invoiced need no credit note; they are just not invoiced.
		Reply early = submittedOrder(world, item, 5);
		Reply earlyShipment = ship(world, early.id(), 5);
		created(returnGoods(world, earlyShipment, 2, key()));
		assertThat(sql(t, "SELECT count(*) FROM credit_notes n JOIN invoices i ON i.id = n.invoice_id WHERE i.order_id = ?", early.id())).isZero();
		Reply three = invoice(world, early.id());
		assertThat(three.number("subtotal")).isEqualTo(3_000);
		created(returnGoods(world, earlyShipment, 1, key()));
		Reply afterReturn = invoiceById(t, three.id());
		assertThat(afterReturn.number("creditedAmount")).isEqualTo(1_100);
		assertThat(afterReturn.text("status")).isEqualTo("PARTIALLY_PAID");
		assertThat(afterReturn.number("openAmount")).isEqualTo(2_200);
		assertReconciled(t);
	}

	@Test
	void aReversedReceiptReopensItsInvoicesAndMirrorsItsEntries() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, 20);
		Reply first = invoice(world, shipOrder(world, item, 10));
		Reply second = invoice(world, shipOrder(world, item, 10));
		Reply receipt = bookedDeposit(t, 15_000, first.text("invoiceNo"));
		created(apply(t, receipt.id(), second.id(), 4_000, key()));
		assertThat(invoiceById(t, first.id()).text("status")).isEqualTo("PAID");
		assertThat(invoiceById(t, second.id()).text("status")).isEqualTo("PARTIALLY_PAID");

		String accounting = login(t.accounting());
		refused(call("POST", "/api/receipts/" + receipt.id() + "/reverse", accounting, "{\"reason\":\" \"}"), 400, "INVALID_REQUEST");
		Reply reversed = ok(call("POST", "/api/receipts/" + receipt.id() + "/reverse", accounting, "{\"reason\":\"deposit bounced\"}"));
		assertThat(reversed.text("status")).isEqualTo("REVERSED");
		assertThat(List.of(reversed.number("amount"), reversed.number("appliedAmount"), reversed.number("unappliedAmount")))
				.containsExactly(15_000L, 0L, 0L);
		assertThat(reversed.text("reversalReason")).isEqualTo("deposit bounced");
		// Nothing was deleted: the applications are still there, each with its counterpart.
		List<Long> amounts = new ArrayList<>();
		reversed.body().get("applications").forEach(a -> amounts.add(a.get("amount").asLong()));
		assertThat(amounts).containsExactlyInAnyOrder(11_000L, 4_000L, -11_000L, -4_000L);
		for (Reply invoice : List.of(first, second)) {
			Reply open = invoiceById(t, invoice.id());
			assertThat(open.text("status")).isEqualTo("OPEN");
			assertThat(open.number("paidAmount")).isZero();
		}
		// Each of the receipt's two entries has a mirror, and together they cancel out.
		List<JsonNode> entries = entries(t, "RECEIPT", receipt.text("receiptNo"));
		assertThat(entries).hasSize(4);
		assertBalanced(entries);
		assertThat(entries).filteredOn(e -> !e.get("reversesEntryId").isNull()).hasSize(2);
		assertThat(entries).filteredOn(e -> !e.get("reversedByEntryId").isNull()).hasSize(2);
		for (String account : List.of(Ledger.CASH, Ledger.RECEIVABLE, Ledger.ADVANCES)) {
			assertThat(entries.stream().mapToLong(e -> movement(e, account)).sum()).as(account).isZero();
		}

		refused(call("POST", "/api/receipts/" + receipt.id() + "/reverse", accounting, "{\"reason\":\"again\"}"), 409, "RECEIPT_ALREADY_REVERSED");
		refused(apply(t, receipt.id(), first.id(), 1, key()), 409, "RECEIPT_REVERSED");
		assertThat(entries(t, "RECEIPT", receipt.text("receiptNo"))).hasSize(4);
		assertReconciled(t);
	}

	// --- Period close -------------------------------------------------------------------------

	@Test
	void aClosedPeriodRefusesPostingsAndCorrectionsGoToTheOpenPeriod() throws Exception {
		Tenant t = newTenant(); // closing a month would stop every other test in a shared tenant
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		String accounting = login(t.accounting());
		LocalDate today = Ledger.today();
		YearMonth last = YearMonth.from(today).minusMonths(1);
		LocalDate lastMonth = last.atDay(15);
		String closeLast = "/api/ledger/periods/" + last.getYear() + "/" + last.getMonthValue() + "/close";

		receive(world, item, 20);
		Reply order = submittedOrder(world, item, 20);
		Reply firstShipment = ship(world, order.id(), 10);
		Reply old = created(invoice(world, order.id(), key(), lastMonth)); // 11,000, dated last month
		assertThat(old.text("invoiceDate")).isEqualTo(lastMonth.toString());
		String oldEvent = unique("EV");
		ok(notify(depositBody(oldEvent, t.accountNo(), 5_000, old.text("invoiceNo"), lastMonth)));
		assertThat(awaitEvent(oldEvent)).isEqualTo("PROCESSED");
		Reply oldReceipt = receipt(t, receiptIds(t, oldEvent).get(0));
		assertThat(oldReceipt.text("receiptDate")).isEqualTo(lastMonth.toString());
		Reply secondShipment = ship(world, order.id(), 10);
		String trialBalance = "/api/ledger/trial-balance?year=" + last.getYear() + "&month=" + last.getMonthValue();
		JsonNode before = ok(call("GET", trialBalance, accounting, null)).body();
		assertThat(before.get("closed").asBoolean()).isFalse();
		assertThat(before.get("periodDebit").asLong()).isEqualTo(16_000);

		// Closing needs the permission, a reason, and a month that has begun; it happens once and is audited.
		refused(call("POST", closeLast, login(t.sales()), "{\"reason\":\"month end\"}"), 403, "FORBIDDEN");
		refused(call("POST", closeLast, accounting, "{}"), 400, "INVALID_REQUEST");
		YearMonth next = YearMonth.from(today).plusMonths(1);
		refused(call("POST", "/api/ledger/periods/" + next.getYear() + "/" + next.getMonthValue() + "/close", accounting,
				"{\"reason\":\"too early\"}"), 409, "PERIOD_IN_FUTURE");
		Reply closed = ok(call("POST", closeLast, accounting, "{\"reason\":\"month end\"}"));
		assertThat(closed.text("status")).isEqualTo("CLOSED");
		assertThat(closed.text("reason")).isEqualTo("month end");
		assertThat(closed.text("closedBy")).isEqualTo(userId(t.accounting()).toString());
		refused(call("POST", closeLast, accounting, "{\"reason\":\"again\"}"), 409, "PERIOD_ALREADY_CLOSED");
		assertThat(sql(t, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'PERIOD_CLOSED' AND target_id = ?",
				t.id(), last.toString())).isEqualTo(1);
		assertThat(ok(call("GET", "/api/ledger/periods", accounting, null)).body()).hasSize(1);

		// A new document dated in the closed month is refused; dated today it is posted.
		refused(invoice(world, order.id(), key(), lastMonth), 409, "PERIOD_CLOSED");
		Reply current = created(invoice(world, order.id(), key(), null));
		assertThat(current.text("invoiceDate")).isEqualTo(today.toString());
		// A deposit the bank dates in the closed month arrives late: booked today, value date kept.
		String lateEvent = unique("EV");
		ok(notify(depositBody(lateEvent, t.accountNo(), 6_000, old.text("invoiceNo"), lastMonth)));
		assertThat(awaitEvent(lateEvent)).isEqualTo("PROCESSED");
		Reply lateReceipt = receipt(t, receiptIds(t, lateEvent).get(0));
		assertThat(lateReceipt.text("receiptDate")).isEqualTo(today.toString());
		assertThat(lateReceipt.text("valueDate")).isEqualTo(lastMonth.toString());
		assertThat(entries(t, "RECEIPT", lateReceipt.text("receiptNo")).get(0).get("entryDate").asString()).isEqualTo(today.toString());
		assertThat(invoiceById(t, old.id()).text("status")).isEqualTo("PAID");

		// Correcting documents of the closed month: the correction is dated today, the originals do not move.
		Reply voided = ok(call("POST", "/api/invoices/" + old.id() + "/void", accounting, "{\"reason\":\"wrong customer\"}"));
		JsonNode note = voided.body().get("creditNotes").get(0);
		assertThat(note.get("creditDate").asString()).isEqualTo(today.toString());
		assertThat(entries(t, "CREDIT_NOTE", note.get("creditNo").asString()).get(0).get("entryDate").asString()).isEqualTo(today.toString());
		JsonNode oldEntry = entries(t, "INVOICE", old.text("invoiceNo")).get(0);
		assertThat(oldEntry.get("entryDate").asString()).isEqualTo(lastMonth.toString());
		Reply bounced = ok(call("POST", "/api/receipts/" + oldReceipt.id() + "/reverse", accounting, "{\"reason\":\"deposit bounced\"}"));
		assertThat(bounced.text("status")).isEqualTo("REVERSED");
		List<JsonNode> oldReceiptEntries = entries(t, "RECEIPT", oldReceipt.text("receiptNo"));
		assertThat(oldReceiptEntries.get(0).get("entryDate").asString()).isEqualTo(lastMonth.toString());
		assertThat(oldReceiptEntries).filteredOn(e -> !e.get("reversesEntryId").isNull())
				.isNotEmpty().allMatch(e -> e.get("entryDate").asString().equals(today.toString()));

		// The database refuses the same thing when the application's role tries it directly.
		UUID admin = userId(t.admin());
		assertThatThrownBy(() -> scoped(t, () -> jdbc.queryForObject("""
				INSERT INTO journal_entries (tenant_id, entry_date, description, source_type, source_id, created_by)
				VALUES (?, ?, 'direct', 'INVOICE', 'DIRECT', ?) RETURNING id""", Long.class, t.id(), lastMonth, admin)))
				.rootCause().hasMessageContaining("PERIOD_CLOSED");
		long oldEntryId = oldEntry.get("id").asLong();
		assertThatThrownBy(() -> scoped(t, () -> {
			String line = "INSERT INTO journal_lines (tenant_id, entry_id, line_no, account_code, debit, credit) VALUES (?, ?, ?, ?, ?, ?)";
			jdbc.update(line, t.id(), oldEntryId, 98, Ledger.CASH, 5, 0);
			jdbc.update(line, t.id(), oldEntryId, 99, Ledger.REVENUE, 0, 5);
			return null;
		})).rootCause().hasMessageContaining("PERIOD_CLOSED");
		assertThatThrownBy(() -> scoped(t, () -> jdbc.update(
				"INSERT INTO fiscal_periods (tenant_id, year, month, status) VALUES (?, 1999, 1, 'OPEN')", t.id())))
				.isInstanceOf(DataAccessException.class);

		// The closed month reads exactly as it did when it was closed.
		JsonNode after = ok(call("GET", trialBalance, accounting, null)).body();
		assertThat(after.get("closed").asBoolean()).isTrue();
		assertThat(after.get("balanced").asBoolean()).isTrue();
		assertThat(after.get("accounts")).isEqualTo(before.get("accounts"));
		assertReconciled(t);

		// With the current month closed as well, nothing can be posted any more.
		YearMonth now = YearMonth.from(today);
		ok(call("POST", "/api/ledger/periods/" + now.getYear() + "/" + now.getMonthValue() + "/close", accounting,
				"{\"reason\":\"closing early for the test\"}"));
		refused(invoice(world, order.id(), key(), null), 409, "PERIOD_CLOSED"); // the ten units the void released
		refused(apply(t, lateReceipt.id(), current.id(), 1_000, key()), 409, "PERIOD_CLOSED");
		refused(call("POST", "/api/receipts/" + lateReceipt.id() + "/reverse", accounting, "{\"reason\":\"x\"}"), 409, "PERIOD_CLOSED");
		refused(call("POST", "/api/invoices/" + current.id() + "/void", accounting, "{\"reason\":\"x\"}"), 409, "PERIOD_CLOSED");
		// A return of goods that are not on a standing invoice is not a posting and still goes through;
		// one that needs a credit note is refused as a whole.
		created(returnGoods(world, firstShipment, 10, key()));
		refused(returnGoods(world, secondShipment, 1, key()), 409, "PERIOD_CLOSED");
		assertThat(order(world, order.id()).body().get("lines").get(0).get("returnedQty").asLong()).isEqualTo(10);
		// A deposit is kept in the inbox and tried again later; it is not lost and not booked.
		String blocked = unique("EV");
		ok(notify(depositBody(blocked, t.accountNo(), 700, null, today)));
		Map<String, Object> status = awaitFailure(blocked);
		assertThat((String) status.get("last_error")).contains("PERIOD_CLOSED");
		assertThat((String) status.get("status")).isIn("RECEIVED", "PROCESSING");
		assertThat(receiptIds(t, blocked)).isEmpty();
		assertReconciled(t);
	}

	// --- Credit exposure ----------------------------------------------------------------------

	@Test
	void creditExposureIsOpenReceivablesPlusUnbilledOrders() {
		Tenant t = tenant();
		World world = newWorld(t, 10_000); // room for three orders of 3,300
		UUID item = newItem(t, 1_000);
		receive(world, item, 3);
		Reply first = submittedOrder(world, item, 3);
		assertThat(first.text("status")).isEqualTo("CONFIRMED");
		ship(world, first.id(), 3);
		Reply invoice = invoice(world, first.id()); // the order is now a receivable of 3,300, not an unbilled order

		assertThat(submittedOrder(world, item, 3).text("status")).isEqualTo("CONFIRMED"); // 3,300 + 3,300
		assertThat(submittedOrder(world, item, 3).text("status")).isEqualTo("CONFIRMED"); // 9,900
		Reply fourth = submittedOrder(world, item, 3);
		assertThat(fourth.text("status")).isEqualTo("PENDING_APPROVAL");
		assertThat(fourth.body().get("approvalReasons").get(0).asString()).isEqualTo("CREDIT_LIMIT");
		assertThat(scoped(t, () -> jdbc.queryForObject("""
				SELECT after_state ->> 'creditExposure' FROM audit_log
				WHERE tenant_id = ? AND target_id = ? AND action = 'ORDER_SUBMITTED'""", String.class, t.id(), fourth.id().toString())))
				.isEqualTo("9900");
		ok(call("POST", "/api/orders/" + fourth.id() + "/cancel", login(t.sales()),
				"{\"version\":" + fourth.number("version") + ",\"reason\":\"over the limit\"}"));

		// A partial payment frees exactly what was paid; it is not enough for another order.
		bookedDeposit(t, 3_000, invoice.text("invoiceNo"));
		Reply fifth = submittedOrder(world, item, 3); // 300 + 6,600 + 3,300 = 10,200
		assertThat(fifth.text("status")).isEqualTo("PENDING_APPROVAL");
		ok(call("POST", "/api/orders/" + fifth.id() + "/cancel", login(t.sales()),
				"{\"version\":" + fifth.number("version") + ",\"reason\":\"over the limit\"}"));
		// Paid in full, the first order no longer counts at all.
		bookedDeposit(t, 300, invoice.text("invoiceNo"));
		assertThat(submittedOrder(world, item, 3).text("status")).isEqualTo("CONFIRMED"); // 0 + 6,600 + 3,300
		assertThat(submittedOrder(world, item, 3).text("status")).isEqualTo("PENDING_APPROVAL");
	}

	// --- Tenants and roles --------------------------------------------------------------------

	@Test
	void billingDataCannotCrossTenants() {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID orderId = shippedOrder(world, newItem(t, 1_000), 10);
		Reply invoice = invoice(world, orderId);
		Reply receipt = bookedDeposit(t, 2_000, null);
		String nuri = login("admin@nuri.example");

		refused(call("GET", "/api/invoices/" + invoice.id(), nuri, null), 404, "INVOICE_NOT_FOUND");
		refused(call("POST", "/api/invoices/" + invoice.id() + "/void", nuri, "{\"reason\":\"x\"}"), 404, "INVOICE_NOT_FOUND");
		refused(call("GET", "/api/receipts/" + receipt.id(), nuri, null), 404, "RECEIPT_NOT_FOUND");
		refused(call("POST", "/api/receipts/" + receipt.id() + "/reverse", nuri, "{\"reason\":\"x\"}"), 404, "RECEIPT_NOT_FOUND");
		refused(call("POST", "/api/receipts/" + receipt.id() + "/applications", nuri,
				"{\"invoiceId\":\"" + invoice.id() + "\",\"amount\":1}", "Idempotency-Key", key()), 404, "INVOICE_NOT_FOUND");
		refused(call("POST", "/api/orders/" + orderId + "/invoices", nuri, null, "Idempotency-Key", key()), 404, "ORDER_NOT_FOUND");
		assertThat(ok(call("GET", "/api/invoices?orderId=" + orderId, nuri, null)).body().get("items")).isEmpty();
		assertThat(ok(call("GET", "/api/ledger/entries?sourceType=INVOICE&sourceId=" + invoice.text("invoiceNo"), nuri, null))
				.body().get("items")).isEmpty();

		// A deposit into NURI's account that names this tenant's invoice is NURI's money and touches nothing here.
		String nuriAccount = asOwner(db -> db.queryForObject("SELECT account_no FROM bank_accounts WHERE tenant_id = ?", String.class, NURI));
		String eventId = unique("EV");
		ok(notify(depositBody(eventId, nuriAccount, 777, invoice.text("invoiceNo"), Ledger.today())));
		assertThat(awaitEvent(eventId)).isEqualTo("PROCESSED");
		assertThat(receiptIds(t, eventId)).isEmpty();
		Map<String, Object> theirs = scoped(NURI, "admin@nuri.example", () -> jdbc.queryForMap("""
				SELECT r.tenant_id, r.status, r.applied_amount, r.customer_id FROM receipts r
				JOIN bank_events e ON e.id = r.bank_event_id WHERE e.event_id = ?""", eventId));
		assertThat(theirs).containsEntry("tenant_id", NURI).containsEntry("status", "UNMATCHED").containsEntry("applied_amount", 0L);
		assertThat(theirs.get("customer_id")).isNull();
		Reply untouched = invoiceById(t, invoice.id());
		assertThat(untouched.text("status")).isEqualTo("OPEN");
		assertThat(untouched.number("paidAmount")).isZero();
		// The mock bank is driven from inside the application, so it refuses another tenant's account.
		refused(call("POST", "/api/mock-bank/deposits", login(t.accounting()),
				"{\"accountNo\":\"" + nuriAccount + "\",\"amount\":1000}"), 403, "FORBIDDEN");

		// Row-level security on every new table: NURI's scope sees and writes nothing of this tenant.
		for (String table : List.of("accounts", "fiscal_periods", "journal_entries", "journal_lines", "invoices", "invoice_lines",
				"credit_notes", "credit_note_lines", "bank_accounts", "bank_events", "receipts", "receipt_applications")) {
			assertThat(scoped(NURI, "admin@nuri.example",
					() -> jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Long.class, t.id()))).as(table).isZero();
			assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)).as(table + " without a scope").isZero();
		}
		UUID nuriAdmin = userId("admin@nuri.example");
		assertThatThrownBy(() -> scoped(NURI, "admin@nuri.example", () -> jdbc.update("""
				INSERT INTO journal_entries (tenant_id, entry_date, description, source_type, source_id, created_by)
				VALUES (?, CURRENT_DATE, 'x', 'INVOICE', 'X', ?)""", t.id(), nuriAdmin)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		assertThatThrownBy(() -> scoped(NURI, "admin@nuri.example", () -> jdbc.update("""
				INSERT INTO fiscal_periods (tenant_id, year, month, status, closed_by, closed_at, reason)
				VALUES (?, 2001, 1, 'CLOSED', ?, now(), 'x')""", t.id(), nuriAdmin)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		assertThatThrownBy(() -> scoped(NURI, "admin@nuri.example", () -> jdbc.update("""
				INSERT INTO receipt_applications (tenant_id, receipt_id, invoice_id, amount, reason, created_by)
				VALUES (?, ?, ?, 1, 'MANUAL', ?)""", t.id(), receipt.id(), invoice.id(), nuriAdmin)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		// The functions around the inbox give away nothing but what their one purpose needs.
		assertThat(scoped(NURI, "admin@nuri.example", () -> jdbc.queryForObject(
				"SELECT count(*) FROM bank_events WHERE event_id = ?", Long.class, eventId))).isEqualTo(1);
		assertThat(scoped(t, () -> jdbc.queryForObject("SELECT count(*) FROM bank_events WHERE event_id = ?", Long.class, eventId))).isZero();
	}

	@Test
	void onlyAccountingAndAdminsInvoiceMatchAndClose() {
		Tenant t = tenant();
		String id = UUID.randomUUID().toString();
		for (String email : List.of(t.sales(), t.warehouse())) {
			String cookie = login(email);
			refused(call("POST", "/api/orders/" + id + "/invoices", cookie, null, "Idempotency-Key", key()), 403, "FORBIDDEN");
			refused(call("POST", "/api/invoices/" + id + "/void", cookie, "{\"reason\":\"x\"}"), 403, "FORBIDDEN");
			refused(call("POST", "/api/receipts/" + id + "/applications", cookie, "{\"invoiceId\":\"" + id + "\",\"amount\":1}",
					"Idempotency-Key", key()), 403, "FORBIDDEN");
			refused(call("POST", "/api/receipts/" + id + "/reverse", cookie, "{\"reason\":\"x\"}"), 403, "FORBIDDEN");
			refused(call("POST", "/api/ledger/periods/2000/1/close", cookie, "{\"reason\":\"x\"}"), 403, "FORBIDDEN");
			refused(call("POST", "/api/mock-bank/deposits", cookie, "{\"accountNo\":\"" + t.accountNo() + "\",\"amount\":1}"), 403, "FORBIDDEN");
			for (String path : List.of("/api/ledger/entries", "/api/ledger/trial-balance", "/api/ledger/reconciliation",
					"/api/ledger/periods", "/api/bank/events")) {
				refused(call("GET", path, cookie, null), 403, "FORBIDDEN");
			}
			// What a customer owes and has paid is open to the whole tenant.
			ok(call("GET", "/api/invoices", cookie, null));
			ok(call("GET", "/api/receipts", cookie, null));
		}
		for (String email : List.of(t.accounting(), t.admin())) {
			String cookie = login(email);
			refused(call("POST", "/api/orders/" + id + "/invoices", cookie, null, "Idempotency-Key", key()), 404, "ORDER_NOT_FOUND");
			refused(call("POST", "/api/invoices/" + id + "/void", cookie, "{\"reason\":\"x\"}"), 404, "INVOICE_NOT_FOUND");
			refused(call("POST", "/api/receipts/" + id + "/reverse", cookie, "{\"reason\":\"x\"}"), 404, "RECEIPT_NOT_FOUND");
			for (String path : List.of("/api/ledger/entries", "/api/ledger/trial-balance", "/api/ledger/reconciliation",
					"/api/ledger/periods", "/api/bank/events")) {
				ok(call("GET", path, cookie, null));
			}
		}
		for (String path : List.of("/api/invoices", "/api/receipts", "/api/ledger/entries", "/api/mock-bank", "/api/bank/events")) {
			refused(call("GET", path, null, null), 401, "UNAUTHENTICATED");
		}
		refused(call("POST", "/api/mock-bank/deposits", null, "{\"accountNo\":\"" + t.accountNo() + "\",\"amount\":1}"), 401, "UNAUTHENTICATED");
	}

	// --- The mock bank ------------------------------------------------------------------------

	@Test
	void theMockBankDeliversThroughTheWebhook() throws Exception {
		Tenant t = tenant();
		String accounting = login(t.accounting());
		Reply status = ok(call("GET", "/api/mock-bank", login(t.sales()), null));
		assertThat(status.body().get("enabled").asBoolean()).isTrue();
		assertThat(status.body().get("accounts").get(0).get("accountNo").asString()).isEqualTo(t.accountNo());
		String base = "{\"accountNo\":\"" + t.accountNo() + "\",\"amount\":1234,\"memo\":\"mock\",\"mode\":\"";

		Reply normal = ok(call("POST", "/api/mock-bank/deposits", accounting, base + "NORMAL\"}"));
		assertThat(normal.body().get("deliveries")).hasSize(1);
		assertThat(normal.body().get("deliveries").get(0).get("httpStatus").asInt()).isEqualTo(200);
		assertThat(normal.body().get("deliveries").get(0).get("body").asString()).contains("STORED");
		assertThat(awaitEvent(normal.text("eventId"))).isEqualTo("PROCESSED");
		assertThat(receipt(t, receiptIds(t, normal.text("eventId")).get(0)).number("amount")).isEqualTo(1234);

		Reply twice = ok(call("POST", "/api/mock-bank/deposits", accounting, base + "DUPLICATE\"}"));
		assertThat(twice.body().get("deliveries").get(0).get("body").asString()).contains("STORED");
		assertThat(twice.body().get("deliveries").get(1).get("body").asString()).contains("DUPLICATE");
		assertThat(awaitEvent(twice.text("eventId"))).isEqualTo("PROCESSED");
		assertThat(receiptIds(t, twice.text("eventId"))).hasSize(1);

		Reply altered = ok(call("POST", "/api/mock-bank/deposits", accounting, base + "WRONG_AMOUNT\"}"));
		assertThat(altered.body().get("deliveries").get(1).get("body").asString()).contains("CONFLICT");
		// Either the conflict came first and nothing was booked, or the first copy was already booked and stands.
		String end = awaitEvent(altered.text("eventId"));
		assertThat(end).isIn("QUARANTINED", "PROCESSED");
		assertThat(receiptIds(t, altered.text("eventId"))).hasSize(end.equals("PROCESSED") ? 1 : 0);
		assertThat(eventStatus(altered.text("eventId")).get("conflicting")).isEqualTo(true);

		Reply delayed = ok(call("POST", "/api/mock-bank/deposits", accounting, base + "DELAYED\",\"delaySeconds\":1}"));
		assertThat(delayed.body().get("deliveries")).isEmpty();
		assertThat(delayed.number("scheduledInSeconds")).isEqualTo(1);
		for (int i = 0; i < 300 && eventStatus(delayed.text("eventId")) == null; i++) {
			Thread.sleep(100);
		}
		assertThat(awaitEvent(delayed.text("eventId"))).isEqualTo("PROCESSED");

		Reply nobody = ok(call("POST", "/api/mock-bank/deposits", accounting, "{\"accountNo\":\"000-000-"
				+ String.format("%06d", (int) (Math.random() * 1_000_000)) + "\",\"amount\":1}"));
		assertThat(nobody.body().get("deliveries").get(0).get("body").asString()).contains("QUARANTINED");
		Reply events = ok(call("GET", "/api/bank/events?limit=200", accounting, null));
		List<String> seen = new ArrayList<>();
		events.body().get("items").forEach(event -> seen.add(event.get("eventId").asString()));
		assertThat(seen).contains(normal.text("eventId"), twice.text("eventId"), altered.text("eventId"), delayed.text("eventId"))
				.doesNotContain(nobody.text("eventId"));
		assertReconciled(t);
	}

	// --- Invariants ---------------------------------------------------------------------------

	@Test
	// Reads the ledger as MOA's accounting user, whose role another test changes for a moment.
	@ResourceLock(value = PlatformIntegrationTest.MOA_STATE, mode = ResourceAccessMode.READ)
	void theBooksOfEveryTenantBalanceAndReconcile() {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 3));
		bookedDeposit(t, 5_000, invoice.text("invoiceNo"));

		// One statement, so one consistent snapshot, while the other tests keep posting.
		List<Map<String, Object>> tenants = asOwner(db -> db.queryForList("""
				SELECT t.id,
				       (SELECT count(*) FROM journal_entries e WHERE e.tenant_id = t.id) AS entries,
				       (SELECT coalesce(sum(debit) - sum(credit), 0) FROM journal_lines l WHERE l.tenant_id = t.id) AS imbalance,
				       (SELECT coalesce(sum(debit - credit), 0) FROM journal_lines l WHERE l.tenant_id = t.id AND account_code = '1200')
				     - (SELECT coalesce(sum(total - paid_amount - credited_amount), 0) FROM invoices i WHERE i.tenant_id = t.id) AS receivables,
				       (SELECT coalesce(sum(credit - debit), 0) FROM journal_lines l WHERE l.tenant_id = t.id AND account_code = '2200')
				     - (SELECT coalesce(sum(amount - applied_amount), 0) FROM receipts r WHERE r.tenant_id = t.id AND reversed_at IS NULL) AS advances,
				       (SELECT coalesce(sum(debit - credit), 0) FROM journal_lines l WHERE l.tenant_id = t.id AND account_code = '1100')
				     - (SELECT coalesce(sum(amount), 0) FROM receipts r
				        WHERE r.tenant_id = t.id AND reversed_at IS NULL AND payment_attempt_id IS NULL) AS cash,
				       -- Since phase 5 money that came through a payment gateway sits in the clearing account, not in the bank.
				       (SELECT coalesce(sum(debit - credit), 0) FROM journal_lines l WHERE l.tenant_id = t.id AND account_code = '1150')
				     - (SELECT coalesce(sum(amount), 0) FROM receipts r
				        WHERE r.tenant_id = t.id AND reversed_at IS NULL AND payment_attempt_id IS NOT NULL) AS clearing,
				       (SELECT coalesce(sum(amount), 0) FROM receipts r
				        WHERE r.tenant_id = t.id AND reversed_at IS NULL AND payment_attempt_id IS NOT NULL)
				     - (SELECT coalesce(sum(amount - canceled_amount), 0) FROM payment_attempts p
				        WHERE p.tenant_id = t.id AND p.status IN ('DONE', 'PARTIAL_CANCELED', 'CANCELED')) AS gateway
				FROM tenants t"""));
		assertThat(tenants).extracting(row -> row.get("id")).contains(MOA, NURI, t.id());
		for (Map<String, Object> row : tenants) {
			for (String figure : List.of("imbalance", "receivables", "advances", "cash", "clearing", "gateway")) {
				assertThat(((Number) row.get(figure)).longValue()).as("%s of tenant %s", figure, row.get("id")).isZero();
			}
		}
		assertThat(tenants).filteredOn(row -> row.get("id").equals(t.id())).allMatch(row -> ((Number) row.get("entries")).longValue() > 0);

		// Every single entry balances, and every counter agrees with the rows it counts.
		Map<String, String> broken = new java.util.LinkedHashMap<>();
		broken.put("entries that do not balance", """
				SELECT count(*) FROM (SELECT entry_id FROM journal_lines GROUP BY entry_id
				                      HAVING sum(debit) <> sum(credit) OR count(*) < 2) x""");
		broken.put("entries without lines", "SELECT count(*) FROM journal_entries e WHERE NOT EXISTS (SELECT 1 FROM journal_lines l WHERE l.entry_id = e.id)");
		broken.put("entries reversed more than once", """
				SELECT count(*) FROM (SELECT reverses_entry_id FROM journal_entries WHERE reverses_entry_id IS NOT NULL
				                      GROUP BY reverses_entry_id HAVING count(*) > 1) x""");
		broken.put("invoices whose paid amount is not the sum of their applications", """
				SELECT count(*) FROM invoices i WHERE i.paid_amount <>
				    (SELECT coalesce(sum(a.amount), 0) FROM receipt_applications a WHERE a.invoice_id = i.id)""");
		broken.put("invoices whose credited amount is not the sum of their credit notes", """
				SELECT count(*) FROM invoices i WHERE i.credited_amount <>
				    (SELECT coalesce(sum(n.total), 0) FROM credit_notes n WHERE n.invoice_id = i.id)""");
		broken.put("invoices paid or credited beyond their total", "SELECT count(*) FROM invoices WHERE paid_amount + credited_amount > total OR paid_amount < 0");
		broken.put("receipts whose applied amount is not the sum of their applications", """
				SELECT count(*) FROM receipts r WHERE r.applied_amount <>
				    (SELECT coalesce(sum(a.amount), 0) FROM receipt_applications a WHERE a.receipt_id = r.id)""");
		broken.put("order lines whose invoiced quantity is not what their standing invoices carry", """
				SELECT count(*) FROM sales_order_lines l WHERE l.invoiced_qty <>
				    (SELECT coalesce(sum(il.quantity), 0) FROM invoice_lines il WHERE il.order_line_id = l.id)
				  - (SELECT coalesce(sum(cl.quantity), 0) FROM credit_note_lines cl
				     JOIN credit_notes n ON n.id = cl.credit_note_id AND n.kind = 'VOID'
				     JOIN invoice_lines il ON il.id = cl.invoice_line_id WHERE il.order_line_id = l.id)""");
		broken.put("order lines invoiced beyond what shipped", "SELECT count(*) FROM sales_order_lines WHERE invoiced_qty > shipped_qty");
		broken.put("entries dated in a period that was already closed when they were written", """
				SELECT count(*) FROM journal_entries e JOIN fiscal_periods p ON p.tenant_id = e.tenant_id
				    AND p.year = extract(year FROM e.entry_date) AND p.month = extract(month FROM e.entry_date)
				WHERE p.status = 'CLOSED' AND e.created_at > p.closed_at""");
		broken.put("processed bank events without exactly one receipt", """
				SELECT count(*) FROM bank_events e WHERE e.status = 'PROCESSED' AND e.source <> 'TOSS'
				    AND (SELECT count(*) FROM receipts r WHERE r.bank_event_id = e.id) <> 1""");
		// A Toss notification is not a deposit: it only says "look at this payment", and the receipt hangs on the attempt.
		broken.put("gateway notifications with a receipt of their own", """
				SELECT count(*) FROM bank_events e WHERE e.source = 'TOSS'
				    AND EXISTS (SELECT 1 FROM receipts r WHERE r.bank_event_id = e.id)""");
		broken.put("payment attempts whose standing receipt is not what the gateway still holds", """
				SELECT count(*) FROM payment_attempts p WHERE p.status IN ('DONE', 'PARTIAL_CANCELED', 'CANCELED')
				    AND p.amount - p.canceled_amount <> (SELECT coalesce(sum(r.amount), 0) FROM receipts r
				        WHERE r.payment_attempt_id = p.id AND r.reversed_at IS NULL)""");
		broken.put("receipts of payment attempts that were never approved", """
				SELECT count(*) FROM receipts r JOIN payment_attempts p ON p.id = r.payment_attempt_id
				WHERE p.status NOT IN ('DONE', 'PARTIAL_CANCELED', 'CANCELED')""");
		broken.put("receipts of events that were not processed", """
				SELECT count(*) FROM receipts r JOIN bank_events e ON e.id = r.bank_event_id WHERE e.status <> 'PROCESSED'""");
		broken.forEach((what, query) -> {
			Long found = asOwner(db -> db.queryForObject(query, Long.class));
			assertThat(found).as(what).isZero();
		});

		// The same through the API, for both demo tenants and this one.
		for (String accounting : List.of("accounting@moa.example", "accounting@nuri.example", t.accounting())) {
			Reply reconciliation = ok(call("GET", "/api/ledger/reconciliation", login(accounting), null));
			assertThat(reconciliation.body().get("balanced").asBoolean()).as(accounting).isTrue();
			Reply trialBalance = ok(call("GET", "/api/ledger/trial-balance", login(accounting), null));
			assertThat(trialBalance.body().get("balanced").asBoolean()).as(accounting).isTrue();
			assertThat(trialBalance.body().get("closingDebit").asLong()).isEqualTo(trialBalance.body().get("closingCredit").asLong());
			assertThat(trialBalance.body().get("accounts")).hasSize(7);
		}
	}
}
