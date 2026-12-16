package ledgerly.payments;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import ledgerly.audit.AuditLog;
import ledgerly.billing.ReceiptService;
import ledgerly.billing.ReceiptService.Deposit;
import ledgerly.ledger.Ledger;
import ledgerly.payments.PaymentGateway.Cancel;
import ledgerly.payments.PaymentGateway.Payment;
import ledgerly.payments.PaymentGateway.Rejected;
import ledgerly.payments.PaymentGateway.Settlement;
import ledgerly.payments.PaymentGateway.Unavailable;
import ledgerly.platform.ApiException;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.SystemActor;
import ledgerly.platform.TenantContext;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Card payments through a gateway, from the attempt to the receipt.
 *
 * <p><b>The amount is ours.</b> An attempt is created for an invoice with the amount the server
 * decides. The browser takes the order id to the gateway and brings back a payment key and an
 * amount; that amount is compared with the stored one before the gateway is asked anything, and
 * the gateway's answer is compared with it again before anything is booked.
 *
 * <p><b>Two systems, no shared transaction.</b> Confirming is three steps: mark the attempt
 * CONFIRMING and commit; ask the gateway, outside any database transaction; book and commit.
 * The server can die between any two of them, so the middle step is repeatable (the idempotency
 * key is derived from the attempt id, so the gateway executes it once however often it is sent)
 * and the last step is a function of the gateway's state alone: {@link #apply} takes the payment
 * as the gateway reports it and brings the books to match. The confirm call, the webhook and the
 * recovery job all end in that one function, and all of them queue on one lock per attempt. Who
 * gets there first books; the others find nothing left to do.
 *
 * <p><b>Order does not matter.</b> Because {@code apply} works from the current state and not
 * from the event that triggered it, a cancel notification that overtakes the payment's own
 * notification books the payment first and then the cancel, and a late "done" after a cancel
 * changes nothing.
 */
@Service
public class PaymentService {
	public static final String TARGET = "PAYMENT_ATTEMPT";
	private static final int NOT_FOUND_GRACE_SECONDS = 900;

	public record Attempt(UUID id, String gateway, UUID invoiceId, String invoiceNo, UUID customerId, String orderId,
			String orderName, long amount, String currency, String status, long canceledAmount, Instant approvedAt,
			String failureCode, String failureMessage, UUID receiptId, String receiptNo, Instant createdAt) {}

	public record SettlementLine(String kind, String orderId, String transactionKey, String result, Long gatewayAmount,
			Long ourAmount, long fee, long payOutAmount, LocalDate soldDate, LocalDate paidOutDate) {}

	public record SettlementReport(LocalDate from, LocalDate to, int matched, int amountMismatch, int missingOnOurSide,
			int missingOnGatewaySide, long gatewayAmount, long fees, long payOutAmount, List<SettlementLine> lines) {}

	private record Row(UUID id, UUID invoiceId, String orderId, long amount, String currency, String status, String paymentKey,
			long canceled, Instant confirmStartedAt, Instant createdAt) {
		boolean booked() {
			return status.equals("DONE") || status.equals("PARTIAL_CANCELED") || status.equals("CANCELED");
		}

		boolean open() {
			return status.equals("READY") || status.equals("CONFIRMING");
		}
	}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final PaymentGateway gateway;
	private final ReceiptService receipts;
	private final Ledger ledger;
	private final AuditLog auditLog;
	private final TossSettings settings;
	private final List<Consumer<String>> faults = new CopyOnWriteArrayList<>();

	PaymentService(JdbcTemplate jdbc, TransactionTemplate transactions, PaymentGateway gateway, ReceiptService receipts,
			Ledger ledger, AuditLog auditLog, TossSettings settings) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.gateway = gateway;
		this.receipts = receipts;
		this.ledger = ledger;
		this.auditLog = auditLog;
		this.settings = settings;
	}

	/**
	 * A seam for tests: each fault is handed the order id right after the gateway has confirmed a
	 * payment and before anything is booked, and may throw, which is what a crash at that moment
	 * looks like. Returns the handle that removes the fault again.
	 */
	public Runnable injectFault(Consumer<String> fault) {
		faults.add(fault);
		return () -> faults.remove(fault);
	}

	// --- Starting -----------------------------------------------------------------------------

	/** Creates an attempt to pay what is open on the invoice right now. */
	public Attempt start(UUID invoiceId) {
		requireConfigured();
		return in(() -> {
			TenantContext.Scope scope = TenantContext.required();
			Map<String, Object> invoice = jdbc.queryForList("""
					SELECT i.invoice_no, i.total - i.paid_amount - i.credited_amount AS open, t.currency
					FROM invoices i JOIN tenants t ON t.id = i.tenant_id WHERE i.tenant_id = ? AND i.id = ?""",
					scope.tenantId(), invoiceId).stream().findFirst()
					.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND", "No such invoice in this tenant"));
			long open = ((Number) invoice.get("open")).longValue();
			if (open <= 0) {
				throw new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_PAY", "Nothing is open on this invoice");
			}
			// Letters, digits, - and _ only, 6 to 64 characters, unguessable: the gateway's rules for an order id.
			String orderId = "LG-" + UUID.randomUUID().toString().replace("-", "");
			UUID id = jdbc.queryForObject("""
					INSERT INTO payment_attempts (tenant_id, gateway, invoice_id, order_id, order_name, amount, currency, status,
					    created_by, request_id)
					VALUES (?, ?, ?, ?, ?, ?, ?, 'READY', ?, ?) RETURNING id""", UUID.class, scope.tenantId(), gateway.name(),
					invoiceId, orderId, "Invoice " + invoice.get("invoice_no"), open, String.valueOf(invoice.get("currency")).strip(),
					scope.userId(), RequestIdFilter.current());
			auditLog.record("PAYMENT_ATTEMPT_CREATED", TARGET, id.toString(), null,
					Map.of("status", "READY", "invoiceNo", invoice.get("invoice_no"), "orderId", orderId, "amount", open));
			return view(id);
		});
	}

	// --- Confirming ---------------------------------------------------------------------------

	/**
	 * The customer is back from the gateway with a payment key. Checks the amount against the
	 * attempt, has the gateway confirm, and books. Safe to call any number of times, at the same
	 * time or one after another: the gateway executes the confirmation once and the receipt is
	 * booked once.
	 */
	public Attempt confirm(String orderId, String paymentKey, long amount) {
		requireConfigured();
		Row attempt = in(() -> begin(orderId, paymentKey, amount));
		if (attempt.booked()) {
			return in(() -> view(attempt.id()));
		}
		Payment payment;
		try {
			payment = gateway.confirm(paymentKey, orderId, amount, confirmKey(attempt.id()));
		} catch (Rejected e) {
			in(() -> fail(attempt.id(), "FAILED", e.code(), e.getMessage()));
			throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_REJECTED", e.code() + ": " + e.getMessage());
		} catch (Unavailable e) {
			// Possibly a twin of this very request is still inside the gateway. Look a few times
			// whether the payment has gone through meanwhile before giving up for now.
			payment = settleAfterUnknown(attempt.id(), paymentKey).orElseThrow(() -> new ApiException(HttpStatus.BAD_GATEWAY,
					"PAYMENT_PENDING", "The gateway has not answered; the payment will be checked again and booked if it went through"));
		}
		faults.forEach(fault -> fault.accept(orderId));
		Payment confirmed = payment;
		Attempt result = in(() -> {
			apply(attempt.id(), confirmed);
			return view(attempt.id());
		});
		if (result.status().equals("REVIEW")) {
			throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_NEEDS_REVIEW",
					"The gateway's record does not match this attempt (" + result.failureCode() + "); nothing was booked");
		}
		return result;
	}

	private Optional<Payment> settleAfterUnknown(UUID attemptId, String paymentKey) {
		for (int i = 0; i < 5; i++) {
			try {
				Thread.sleep(400);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return Optional.empty();
			}
			try {
				Optional<Payment> now = gateway.findByPaymentKey(paymentKey);
				if (now.isPresent() && now.get().approved()) {
					return now;
				}
			} catch (Unavailable ignored) {
				// Still no answer.
			}
		}
		return Optional.empty();
	}

	/** Step one of confirming: every check that needs no gateway, and the CONFIRMING mark. */
	private Row begin(String orderId, String paymentKey, long amount) {
		UUID tenantId = TenantContext.required().tenantId();
		UUID id = jdbc.queryForList("SELECT id FROM payment_attempts WHERE tenant_id = ? AND order_id = ?", UUID.class, tenantId,
				orderId).stream().findFirst().orElseThrow(PaymentService::notFound);
		lock(id);
		Row attempt = row(id);
		if (amount != attempt.amount()) {
			// The amount in the browser's URL was changed. The gateway is not even asked.
			throw new ApiException(HttpStatus.CONFLICT, "AMOUNT_MISMATCH",
					"This attempt is for " + attempt.amount() + ", not " + amount);
		}
		if (attempt.paymentKey() != null && !attempt.paymentKey().equals(paymentKey)) {
			throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_KEY_MISMATCH", "This attempt already belongs to another payment");
		}
		if (attempt.booked() || attempt.status().equals("CONFIRMING")) {
			return attempt;
		}
		if (!attempt.status().equals("READY")) {
			throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_NOT_PAYABLE", "This attempt is " + attempt.status());
		}
		jdbc.update("""
				UPDATE payment_attempts SET status = 'CONFIRMING', payment_key = ?, confirm_started_at = now(),
				    version = version + 1, updated_at = now()
				WHERE tenant_id = ? AND id = ?""", paymentKey, tenantId, id);
		return row(id);
	}

	// --- Bringing the books to the gateway's state ---------------------------------------------

	/** For a notification: the attempt is found by its order id under the tenant's scope. */
	boolean applyByOrderId(String orderId, Payment payment) {
		UUID tenantId = TenantContext.required().tenantId();
		Optional<UUID> id = jdbc.queryForList("SELECT id FROM payment_attempts WHERE tenant_id = ? AND order_id = ?", UUID.class,
				tenantId, orderId).stream().findFirst();
		id.ifPresent(found -> apply(found, payment));
		return id.isPresent();
	}

	/**
	 * Makes the books say what the gateway says about one payment. Runs inside a transaction and
	 * under the attempt's lock. Books the receipt if the payment is approved and not yet booked,
	 * then every cancel that is not yet booked, in the order they happened. Calling it again with
	 * the same or an older state does nothing.
	 *
	 * <p>If the gateway's record contradicts the attempt (another order, another payment key,
	 * another amount or currency, more returned than was paid) nothing is booked and the attempt
	 * goes to REVIEW: the server does not guess which side is right about money.
	 */
	void apply(UUID attemptId, Payment payment) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		lock(attemptId);
		Row attempt = row(attemptId);
		if (attempt.status().equals("REVIEW")) {
			return;
		}
		String problem = !payment.orderId().equals(attempt.orderId()) ? "ORDER_ID_MISMATCH"
				: attempt.paymentKey() != null && !attempt.paymentKey().equals(payment.paymentKey()) ? "PAYMENT_KEY_MISMATCH"
				: payment.approved() && payment.totalAmount() != attempt.amount() ? "AMOUNT_MISMATCH"
				: payment.approved() && !payment.currency().equals(attempt.currency()) ? "CURRENCY_MISMATCH" : null;
		if (problem != null) {
			review(attempt, problem, "gateway reports " + payment.totalAmount() + " " + payment.currency() + " for order "
					+ payment.orderId());
			return;
		}
		if (!payment.approved()) {
			if (attempt.open() && payment.status().equals("ABORTED")) {
				fail(attemptId, "FAILED", "GATEWAY_ABORTED", "The gateway reports the payment as aborted");
			} else if (attempt.open() && payment.status().equals("EXPIRED")) {
				fail(attemptId, "EXPIRED", "GATEWAY_EXPIRED", "The gateway reports the payment as expired");
			}
			return;
		}

		LocalDate today = Ledger.today();
		if (!attempt.booked()) {
			LocalDate paidOn = payment.approvedAt() == null ? today
					: payment.approvedAt().atZone(DocumentNumbers.BUSINESS_ZONE).toLocalDate();
			UUID receiptId = receipts.book(Deposit.fromGateway(gateway.name(), payment.paymentKey(), attemptId, attempt.invoiceId(),
					attempt.amount(), paidOn, memo(attempt)));
			jdbc.update("""
					UPDATE payment_attempts SET status = 'DONE', payment_key = ?, approved_at = ?, failure_code = NULL,
					    failure_message = NULL, version = version + 1, updated_at = now()
					WHERE tenant_id = ? AND id = ?""", payment.paymentKey(),
					Timestamp.from(payment.approvedAt() == null ? Instant.now() : payment.approvedAt()), tenantId, attemptId);
			Map<String, Object> after = new LinkedHashMap<>();
			after.put("status", "DONE");
			after.put("amount", attempt.amount());
			after.put("receiptId", receiptId.toString());
			after.put("method", payment.method());
			auditLog.record("PAYMENT_CONFIRMED", TARGET, attemptId.toString(), Map.of("status", attempt.status()), after);
		}

		Set<String> known = new HashSet<>(jdbc.queryForList(
				"SELECT transaction_key FROM payment_cancels WHERE tenant_id = ? AND attempt_id = ?", String.class, tenantId, attemptId));
		long canceled = attempt.booked() ? attempt.canceled() : 0;
		String status = attempt.booked() ? attempt.status() : "DONE";
		List<Cancel> cancels = payment.cancels().stream().filter(Cancel::done).filter(c -> !known.contains(c.transactionKey()))
				.sorted(Comparator.comparing(Cancel::canceledAt, Comparator.nullsLast(Comparator.naturalOrder()))).toList();
		for (Cancel cancel : cancels) {
			if (cancel.transactionKey().isEmpty() || cancel.amount() <= 0 || canceled + cancel.amount() > attempt.amount()) {
				review(row(attemptId), "CANCEL_EXCEEDS_PAYMENT", "gateway reports a cancel of " + cancel.amount());
				return;
			}
			UUID standing = jdbc.queryForObject(
					"SELECT id FROM receipts WHERE tenant_id = ? AND payment_attempt_id = ? AND reversed_at IS NULL", UUID.class,
					tenantId, attemptId);
			long left = attempt.amount() - canceled - cancel.amount();
			String reason = "Gateway cancel " + cancel.transactionKey() + (cancel.reason().isBlank() ? "" : ": " + cancel.reason());
			UUID replacement = receipts.replace(standing, reason.length() > 200 ? reason.substring(0, 200) : reason,
					left == 0 ? null : Deposit.fromGateway(gateway.name(), payment.paymentKey(), attemptId, attempt.invoiceId(), left,
							today, memo(attempt)));
			jdbc.update("""
					INSERT INTO payment_cancels (tenant_id, attempt_id, transaction_key, amount, reason, canceled_at,
					    reversed_receipt_id, replacement_receipt_id, created_by, request_id)
					VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", tenantId, attemptId, cancel.transactionKey(), cancel.amount(),
					cancel.reason().isBlank() ? null : cancel.reason().length() > 200 ? cancel.reason().substring(0, 200) : cancel.reason(),
					Timestamp.from(cancel.canceledAt() == null ? Instant.now() : cancel.canceledAt()), standing, replacement,
					scope.userId(), RequestIdFilter.current());
			canceled += cancel.amount();
			String next = left == 0 ? "CANCELED" : "PARTIAL_CANCELED";
			jdbc.update("""
					UPDATE payment_attempts SET status = ?, canceled_amount = ?, version = version + 1, updated_at = now()
					WHERE tenant_id = ? AND id = ?""", next, canceled, tenantId, attemptId);
			Map<String, Object> after = new LinkedHashMap<>();
			after.put("status", next);
			after.put("canceled", cancel.amount());
			after.put("canceledTotal", canceled);
			after.put("transactionKey", cancel.transactionKey());
			after.put("reversedReceiptId", standing.toString());
			after.put("replacementReceiptId", replacement == null ? null : replacement.toString());
			auditLog.record("PAYMENT_CANCELED", TARGET, attemptId.toString(), Map.of("status", status), after);
			status = next;
		}
	}

	private void review(Row attempt, String code, String detail) {
		jdbc.update("""
				UPDATE payment_attempts SET status = 'REVIEW', failure_code = ?, failure_message = ?, version = version + 1,
				    updated_at = now()
				WHERE tenant_id = ? AND id = ?""", code, detail.length() > 300 ? detail.substring(0, 300) : detail,
				TenantContext.required().tenantId(), attempt.id());
		auditLog.record("PAYMENT_NEEDS_REVIEW", TARGET, attempt.id().toString(), Map.of("status", attempt.status()),
				Map.of("status", "REVIEW", "code", code, "detail", detail));
	}

	/** Ends an attempt that never became a payment. Does nothing once it is booked or already ended. */
	private Void fail(UUID attemptId, String status, String code, String message) {
		lock(attemptId);
		Row attempt = row(attemptId);
		if (attempt.open()) {
			String text = message == null ? "" : message;
			jdbc.update("""
					UPDATE payment_attempts SET status = ?, failure_code = ?, failure_message = ?, version = version + 1,
					    updated_at = now()
					WHERE tenant_id = ? AND id = ?""", status, code, text.length() > 300 ? text.substring(0, 300) : text,
					TenantContext.required().tenantId(), attemptId);
			auditLog.record("PAYMENT_" + status, TARGET, attemptId.toString(), Map.of("status", attempt.status()),
					Map.of("status", status, "code", code));
		}
		return null;
	}

	// --- Cancelling ---------------------------------------------------------------------------

	/**
	 * Returns money through the gateway: everything that is left when {@code amount} is null. The
	 * gateway is asked first, with an idempotency key built from the caller's key, and the books
	 * follow its answer through {@link #apply}; a repeat of the same request changes nothing.
	 */
	public Attempt cancel(UUID attemptId, String reason, Long amount, UUID key) {
		requireConfigured();
		Row attempt = in(() -> {
			Row found = row(attemptId);
			if (!found.status().equals("DONE") && !found.status().equals("PARTIAL_CANCELED")) {
				throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_NOT_CANCELABLE", "This attempt is " + found.status());
			}
			if (amount != null && amount > found.amount() - found.canceled()) {
				throw new ApiException(HttpStatus.CONFLICT, "EXCEEDS_BALANCE",
						(found.amount() - found.canceled()) + " is left of this payment, " + amount + " requested");
			}
			// The reversal is dated today; find out before the gateway moves money that it can be posted.
			ledger.requireOpen(Ledger.today());
			return found;
		});
		Payment payment;
		try {
			payment = gateway.cancel(attempt.paymentKey(), reason, amount, "cancel-" + attemptId + "-" + key);
		} catch (Rejected e) {
			throw new ApiException(HttpStatus.CONFLICT, "CANCEL_REJECTED", e.code() + ": " + e.getMessage());
		} catch (Unavailable e) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "CANCEL_PENDING",
					"The gateway has not answered; send the same request again to find out what happened");
		}
		return in(() -> {
			apply(attemptId, payment);
			return view(attemptId);
		});
	}

	// --- Recovery -----------------------------------------------------------------------------

	/**
	 * Finishes an attempt whose confirmation was started and never recorded, by asking the gateway
	 * what became of it; and retires an attempt nobody came back to. Runs as the system actor.
	 */
	public void recover(UUID tenantId, UUID attemptId) {
		TenantContext.Scope previous = TenantContext.current();
		String previousRequestId = MDC.get("requestId");
		try {
			TenantContext.set(tenantId, SystemActor.ID);
			MDC.put("requestId", "payment-recovery-" + attemptId);
			Row attempt = in(() -> row(attemptId));
			if (attempt.status().equals("READY")) {
				if (attempt.createdAt().isBefore(Instant.now().minusSeconds(settings.readyExpirySeconds()))) {
					in(() -> {
						lock(attemptId);
						// Only an attempt nobody ever came back to: a confirmation may have started meanwhile.
						return row(attemptId).status().equals("READY")
								? fail(attemptId, "EXPIRED", "NOT_COMPLETED", "Nobody completed this payment") : null;
					});
				}
				return;
			}
			if (!attempt.status().equals("CONFIRMING")) {
				return;
			}
			Optional<Payment> found = gateway.findByPaymentKey(attempt.paymentKey());
			if (found.isEmpty()) {
				if (attempt.confirmStartedAt().isBefore(Instant.now().minusSeconds(NOT_FOUND_GRACE_SECONDS))) {
					in(() -> fail(attemptId, "EXPIRED", "NOT_FOUND_AT_GATEWAY", "The gateway knows no such payment"));
				}
				return;
			}
			Payment payment = found.get();
			if (payment.status().equals("IN_PROGRESS")) {
				// Authenticated but never confirmed: our request did not arrive. Send it again, same key.
				try {
					payment = gateway.confirm(attempt.paymentKey(), attempt.orderId(), attempt.amount(), confirmKey(attemptId));
				} catch (Rejected e) {
					in(() -> fail(attemptId, "FAILED", e.code(), e.getMessage()));
					return;
				}
			}
			Payment state = payment;
			in(() -> {
				apply(attemptId, state);
				return null;
			});
		} finally {
			if (previous == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(previous.tenantId(), previous.userId());
			}
			if (previousRequestId == null) {
				MDC.remove("requestId");
			} else {
				MDC.put("requestId", previousRequestId);
			}
		}
	}

	// --- Settlement reconciliation --------------------------------------------------------------

	/**
	 * Compares the gateway's settlement records for sales in a date range with this tenant's
	 * attempts and cancels. A record for another tenant's order is left out; a record for an order
	 * no tenant knows is reported as missing on our side.
	 */
	public SettlementReport settlements(LocalDate from, LocalDate to) {
		requireConfigured();
		if (to.isBefore(from) || from.plusDays(31).isBefore(to)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Give a range of at most 31 days");
		}
		List<Settlement> records;
		try {
			records = gateway.settlements(from, to);
		} catch (Unavailable e) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, "GATEWAY_UNAVAILABLE", "The gateway did not return its settlements");
		}
		return in(() -> {
			UUID tenantId = TenantContext.required().tenantId();
			List<SettlementLine> lines = new ArrayList<>();
			Set<String> seenOrders = new HashSet<>();
			Set<String> seenCancels = new HashSet<>();
			for (Settlement record : records) {
				UUID owner = jdbc.queryForList("SELECT tenant_id FROM payment_attempt_owner(?)", UUID.class, record.orderId()).stream()
						.findFirst().orElse(null);
				if (owner != null && !owner.equals(tenantId)) {
					continue;
				}
				boolean cancel = record.cancelTransactionKey() != null;
				Long gatewayAmount = cancel ? Long.valueOf(Math.abs(record.cancelAmount())) : Long.valueOf(record.amount());
				Long ours = owner == null ? null : cancel
						? jdbc.queryForList("SELECT amount FROM payment_cancels WHERE tenant_id = ? AND transaction_key = ?", Long.class,
								tenantId, record.cancelTransactionKey()).stream().findFirst().orElse(null)
						: jdbc.queryForList(
								"SELECT amount FROM payment_attempts WHERE tenant_id = ? AND order_id = ? AND approved_at IS NOT NULL",
								Long.class, tenantId, record.orderId()).stream().findFirst().orElse(null);
				if (ours != null) {
					(cancel ? seenCancels : seenOrders).add(cancel ? record.cancelTransactionKey() : record.orderId());
				}
				lines.add(new SettlementLine(cancel ? "CANCEL" : "PAYMENT", record.orderId(),
						cancel ? record.cancelTransactionKey() : record.transactionKey(),
						ours == null ? "MISSING_ON_OUR_SIDE" : ours.equals(gatewayAmount) ? "MATCHED" : "AMOUNT_MISMATCH", gatewayAmount,
						ours, record.fee(), record.payOutAmount(), record.soldDate(), record.paidOutDate()));
			}
			jdbc.query("""
					SELECT order_id, amount, (approved_at AT TIME ZONE 'Asia/Seoul')::date AS day FROM payment_attempts
					WHERE tenant_id = ? AND approved_at IS NOT NULL
					  AND (approved_at AT TIME ZONE 'Asia/Seoul')::date BETWEEN ? AND ? ORDER BY approved_at""", rs -> {
						if (!seenOrders.contains(rs.getString("order_id"))) {
							lines.add(new SettlementLine("PAYMENT", rs.getString("order_id"), null, "MISSING_ON_GATEWAY_SIDE", null,
									rs.getLong("amount"), 0, 0, rs.getObject("day", LocalDate.class), null));
						}
					}, tenantId, from, to);
			jdbc.query("""
					SELECT a.order_id, c.transaction_key, c.amount, (c.canceled_at AT TIME ZONE 'Asia/Seoul')::date AS day
					FROM payment_cancels c JOIN payment_attempts a ON a.tenant_id = c.tenant_id AND a.id = c.attempt_id
					WHERE c.tenant_id = ? AND (c.canceled_at AT TIME ZONE 'Asia/Seoul')::date BETWEEN ? AND ?
					ORDER BY c.canceled_at""", rs -> {
						if (!seenCancels.contains(rs.getString("transaction_key"))) {
							lines.add(new SettlementLine("CANCEL", rs.getString("order_id"), rs.getString("transaction_key"),
									"MISSING_ON_GATEWAY_SIDE", null, rs.getLong("amount"), 0, 0, rs.getObject("day", LocalDate.class), null));
						}
					}, tenantId, from, to);
			return new SettlementReport(from, to, count(lines, "MATCHED"), count(lines, "AMOUNT_MISMATCH"),
					count(lines, "MISSING_ON_OUR_SIDE"), count(lines, "MISSING_ON_GATEWAY_SIDE"),
					lines.stream().filter(l -> l.gatewayAmount() != null)
							.mapToLong(l -> l.kind().equals("CANCEL") ? -l.gatewayAmount() : l.gatewayAmount()).sum(),
					lines.stream().mapToLong(SettlementLine::fee).sum(), lines.stream().mapToLong(SettlementLine::payOutAmount).sum(),
					lines);
		});
	}

	private static int count(List<SettlementLine> lines, String result) {
		return (int) lines.stream().filter(line -> line.result().equals(result)).count();
	}

	// --- Reading ------------------------------------------------------------------------------

	private static final String VIEW_SQL = """
			SELECT a.id, a.gateway, a.invoice_id, i.invoice_no, i.customer_id, a.order_id, a.order_name, a.amount, a.currency,
			       a.status, a.canceled_amount, a.approved_at, a.failure_code, a.failure_message, r.id AS receipt_id, r.receipt_no,
			       a.created_at
			FROM payment_attempts a
			JOIN invoices i ON i.tenant_id = a.tenant_id AND i.id = a.invoice_id
			LEFT JOIN receipts r ON r.tenant_id = a.tenant_id AND r.payment_attempt_id = a.id AND r.reversed_at IS NULL
			WHERE a.tenant_id = ?""";

	public Attempt get(UUID attemptId) {
		return in(() -> view(attemptId));
	}

	public List<Attempt> ofInvoice(UUID invoiceId) {
		return in(() -> jdbc.query(VIEW_SQL + " AND a.invoice_id = ? ORDER BY a.created_at DESC, a.id LIMIT 100",
				(rs, i) -> attempt(rs), TenantContext.required().tenantId(), invoiceId));
	}

	private Attempt view(UUID attemptId) {
		return jdbc.query(VIEW_SQL + " AND a.id = ?", (rs, i) -> attempt(rs), TenantContext.required().tenantId(), attemptId)
				.stream().findFirst().orElseThrow(PaymentService::notFound);
	}

	private static Attempt attempt(java.sql.ResultSet rs) throws java.sql.SQLException {
		return new Attempt(rs.getObject("id", UUID.class), rs.getString("gateway"), rs.getObject("invoice_id", UUID.class),
				rs.getString("invoice_no"), rs.getObject("customer_id", UUID.class), rs.getString("order_id"),
				rs.getString("order_name"), rs.getLong("amount"), rs.getString("currency").strip(), rs.getString("status"),
				rs.getLong("canceled_amount"), instant(rs.getTimestamp("approved_at")), rs.getString("failure_code"),
				rs.getString("failure_message"), rs.getObject("receipt_id", UUID.class), rs.getString("receipt_no"),
				instant(rs.getTimestamp("created_at")));
	}

	// --- Helpers ------------------------------------------------------------------------------

	private Row row(UUID attemptId) {
		return jdbc.query("""
				SELECT id, invoice_id, order_id, amount, currency, status, payment_key, canceled_amount, confirm_started_at, created_at
				FROM payment_attempts WHERE tenant_id = ? AND id = ?""",
				(rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getObject("invoice_id", UUID.class), rs.getString("order_id"),
						rs.getLong("amount"), rs.getString("currency").strip(), rs.getString("status"), rs.getString("payment_key"),
						rs.getLong("canceled_amount"), instant(rs.getTimestamp("confirm_started_at")),
						instant(rs.getTimestamp("created_at"))),
				TenantContext.required().tenantId(), attemptId).stream().findFirst().orElseThrow(PaymentService::notFound);
	}

	/**
	 * Everything that changes an attempt queues here first, before it takes any row lock, so the
	 * confirm call, the webhook and the recovery job handle one payment strictly one after another.
	 */
	private void lock(UUID attemptId) {
		jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", (rs, i) -> 0, "payment-attempt:" + attemptId);
	}

	private <T> T in(Supplier<T> work) {
		return transactions.execute(status -> work.get());
	}

	private void requireConfigured() {
		if (!gateway.configured()) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_GATEWAY_NOT_CONFIGURED",
					"No payment gateway keys are configured");
		}
	}

	/** One idempotency key per attempt: however often the confirmation is sent, the gateway runs it once. */
	private static String confirmKey(UUID attemptId) {
		return "confirm-" + attemptId;
	}

	private static String memo(Row attempt) {
		return "Toss " + attempt.orderId();
	}

	private static Instant instant(Timestamp value) {
		return value == null ? null : value.toInstant();
	}

	static ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_ATTEMPT_NOT_FOUND", "No such payment attempt in this tenant");
	}
}
