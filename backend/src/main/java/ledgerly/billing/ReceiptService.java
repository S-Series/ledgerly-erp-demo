package ledgerly.billing;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import ledgerly.audit.AuditLog;
import ledgerly.billing.InvoiceStore.Locked;
import ledgerly.ledger.Ledger;
import ledgerly.platform.ApiException;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.Idempotency;
import ledgerly.platform.Page;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.Sql;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer payments. One bank deposit becomes exactly one receipt; where its money sits is a
 * separate, changing matter recorded in an append-only list of applications.
 *
 * <p>A receipt's money is either applied to invoices or it is the customer's unapplied credit.
 * The ledger mirrors that at every step: applied money has reduced receivables, unapplied money
 * stands in customer advances.
 *
 * <ul>
 * <li>Booking: Dr bank / Cr receivables (applied part) / Cr advances (rest).
 * <li>Applying later: Dr advances / Cr receivables.
 * <li>Releasing (the invoice was credited after it was paid): Dr receivables / Cr advances.
 * <li>Reversing (the deposit bounced): a mirror of every entry the receipt ever caused.
 * </ul>
 */
@Service
public class ReceiptService {
	public static final String TARGET = "RECEIPT";
	/** An invoice number as the demo writes it, with or without a tenant prefix: MOA-IV-2026-000001. */
	private static final Pattern INVOICE_NO = Pattern.compile("(?<![A-Z0-9-])(?:[A-Z0-9]{1,6}-)?IV-\\d{4}-\\d{6}(?![0-9])");
	private static final int MAX_REFERENCES = 10;

	public record Application(UUID id, UUID receiptId, String receiptNo, UUID invoiceId, String invoiceNo, long amount,
			String reason, UUID createdBy, Instant createdAt) {}

	public record Receipt(UUID id, String receiptNo, UUID customerId, String customerCode, String customerName,
			LocalDate receiptDate, LocalDate valueDate, long amount, long appliedAmount, long unappliedAmount, String status,
			String payerName, String memo, String source, String bankAccountNo, UUID paymentAttemptId, String reversalReason,
			Instant reversedAt, int version, Instant createdAt, List<Application> applications) {
		Receipt withApplications(List<Application> applications) {
			return new Receipt(id, receiptNo, customerId, customerCode, customerName, receiptDate, valueDate, amount, appliedAmount,
					unappliedAmount, status, payerName, memo, source, bankAccountNo, paymentAttemptId, reversalReason, reversedAt,
					version, createdAt, applications);
		}
	}

	/**
	 * Money that arrived, as every payment source reports it once it has checked and parsed its own
	 * notification: where it came from ({@code source} and the source's own {@code externalId}),
	 * the proof it rests on, and the plain facts. Nothing below this record knows which source it
	 * was; a second source only has to produce the same record.
	 *
	 * <p>The proof is one of two things, and the database insists on exactly one: a bank deposit
	 * names the inbox event and the bank account it arrived on; a gateway payment names the payment
	 * attempt we started ourselves. A gateway payment also knows which invoice it is for
	 * ({@code invoiceId}); a bank deposit only has a memo that may mention invoice numbers.
	 */
	public record Deposit(String source, String externalId, Long bankEventId, UUID bankAccountId, UUID paymentAttemptId,
			UUID invoiceId, long amount, LocalDate valueDate, String payerName, String memo) {
		/** Money a bank reported on one of the tenant's accounts. */
		public static Deposit fromBank(String source, String externalId, long bankEventId, UUID bankAccountId, long amount,
				LocalDate valueDate, String payerName, String memo) {
			return new Deposit(source, externalId, bankEventId, bankAccountId, null, null, amount, valueDate, payerName, memo);
		}

		/** Money a payment gateway confirmed for one of our own payment attempts. */
		public static Deposit fromGateway(String source, String externalId, UUID paymentAttemptId, UUID invoiceId, long amount,
				LocalDate valueDate, String memo) {
			return new Deposit(source, externalId, null, null, paymentAttemptId, invoiceId, amount, valueDate, null, memo);
		}

		boolean viaGateway() {
			return paymentAttemptId != null;
		}
	}

	public record Posted(UUID receiptId, boolean replayed) {}

	private record Row(UUID id, String receiptNo, UUID customerId, long amount, long applied, boolean reversed) {
		long unapplied() {
			return reversed ? 0 : amount - applied;
		}
	}

	private final JdbcTemplate jdbc;
	private final InvoiceStore invoices;
	private final Ledger ledger;
	private final DocumentNumbers numbers;
	private final Idempotency idempotency;
	private final AuditLog auditLog;

	ReceiptService(JdbcTemplate jdbc, InvoiceStore invoices, Ledger ledger, DocumentNumbers numbers, Idempotency idempotency,
			AuditLog auditLog) {
		this.jdbc = jdbc;
		this.invoices = invoices;
		this.ledger = ledger;
		this.numbers = numbers;
		this.idempotency = idempotency;
		this.auditLog = auditLog;
	}

	// --- Booking a deposit --------------------------------------------------------------------

	/**
	 * Books one deposit as one receipt, inside the transaction of the worker that claimed the bank
	 * event. If the memo names invoices of this tenant, the money goes to them in the order they
	 * are named, each up to its open amount; whatever is left stays unapplied. Invoices are looked
	 * up under the tenant's scope, so a number that belongs to another tenant is simply not found.
	 *
	 * <p>The receipt is dated on the bank's value date. If that date lies in a closed period (the
	 * notification came late), or in the future, it is dated today; the value date is kept.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public UUID book(Deposit deposit) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		LocalDate today = Ledger.today();
		LocalDate date = deposit.valueDate().isAfter(today) ? today : deposit.valueDate();
		if (!date.equals(today) && ledger.isClosed(date)) {
			date = today;
		}

		// A gateway payment was started for one invoice and goes to that one; a bank deposit goes
		// to the invoices its memo names.
		List<String> references;
		Map<String, Locked> named;
		if (deposit.invoiceId() != null) {
			Locked target = invoices.lock(tenantId, deposit.invoiceId());
			references = List.of(target.invoiceNo());
			named = Map.of(target.invoiceNo(), target);
		} else {
			references = references(deposit.memo());
			named = invoices.lockByNumber(tenantId, references).stream()
					.collect(Collectors.toMap(Locked::invoiceNo, Function.identity()));
		}
		UUID customerId = null;
		long remaining = deposit.amount();
		Map<Locked, Long> applied = new LinkedHashMap<>();
		for (String reference : references) {
			Locked invoice = named.get(reference);
			if (invoice == null) {
				continue;
			}
			// A receipt belongs to one customer: the one whose invoice is named first.
			if (customerId == null) {
				customerId = invoice.customerId();
			}
			long take = invoice.customerId().equals(customerId) ? Math.min(remaining, invoice.open()) : 0;
			if (take > 0) {
				applied.put(invoice, take);
				remaining -= take;
			}
		}
		long appliedTotal = deposit.amount() - remaining;

		String receiptNo = numbers.next("RC");
		UUID receiptId = jdbc.queryForObject("""
				INSERT INTO receipts (tenant_id, receipt_no, bank_event_id, bank_account_id, payment_attempt_id, customer_id,
				    receipt_date, value_date, amount, applied_amount, status, payer_name, memo, created_by, request_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
				UUID.class, tenantId, receiptNo, deposit.bankEventId(), deposit.bankAccountId(), deposit.paymentAttemptId(), customerId, date,
				deposit.valueDate(), deposit.amount(), appliedTotal, status(deposit.amount(), appliedTotal), deposit.payerName(),
				deposit.memo(), scope.userId(), RequestIdFilter.current());
		List<Map<String, Object>> appliedTo = new ArrayList<>();
		for (Map.Entry<Locked, Long> entry : applied.entrySet()) {
			insertApplication(scope, receiptId, entry.getKey().id(), entry.getValue(), "AUTO_MATCH", null, null);
			invoices.adjust(tenantId, entry.getKey().id(), entry.getValue(), 0);
			appliedTo.add(Map.of("invoiceNo", entry.getKey().invoiceNo(), "amount", entry.getValue()));
		}
		// Bank money is in the bank; gateway money is owed to us by the gateway until it pays out.
		ledger.post(date, "Deposit " + receiptNo, "RECEIPT", receiptNo, List.of(
				Ledger.Line.debit(deposit.viaGateway() ? Ledger.GATEWAY_CLEARING : Ledger.CASH, deposit.amount()),
				Ledger.Line.credit(Ledger.RECEIVABLE, appliedTotal),
				Ledger.Line.credit(Ledger.ADVANCES, remaining)));

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", status(deposit.amount(), appliedTotal));
		after.put("documentNo", receiptNo);
		after.put("amount", deposit.amount());
		after.put("applied", appliedTo);
		after.put("unapplied", remaining);
		after.put("source", deposit.source());
		after.put("externalId", deposit.externalId());
		after.put("bankEventId", deposit.bankEventId());
		after.put("paymentAttemptId", deposit.paymentAttemptId());
		auditLog.record("RECEIPT_POSTED", TARGET, receiptId.toString(), null, after);
		return receiptId;
	}

	/** Invoice numbers found in a memo, in the order they appear, each once. */
	static List<String> references(String memo) {
		Set<String> found = new LinkedHashSet<>();
		if (memo != null) {
			Matcher matcher = INVOICE_NO.matcher(memo.toUpperCase(java.util.Locale.ROOT));
			while (matcher.find() && found.size() < MAX_REFERENCES) {
				found.add(matcher.group());
			}
		}
		return List.copyOf(found);
	}

	// --- Applying -----------------------------------------------------------------------------

	/**
	 * Puts unapplied money of a receipt on an invoice. The invoice row is locked first and the
	 * receipt row second, and both limits are checked under those locks: the amount may exceed
	 * neither what the invoice still owes nor what the receipt has left. So any number of
	 * concurrent applications against one invoice, or of one receipt, stop exactly at the limit.
	 */
	@Transactional
	public Posted apply(UUID receiptId, UUID invoiceId, long amount, UUID key) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		String hash = Idempotency.hash(List.of("APPLY", receiptId.toString(), invoiceId.toString(), String.valueOf(amount)));
		idempotency.lock("application", key);
		Optional<String> earlier = jdbc.queryForList(
				"SELECT request_hash FROM receipt_applications WHERE tenant_id = ? AND idempotency_key = ?", String.class, tenantId, key)
				.stream().findFirst();
		if (earlier.isPresent()) {
			if (!hash.equals(earlier.get())) {
				throw Idempotency.conflict();
			}
			return new Posted(receiptId, true);
		}
		LocalDate today = Ledger.today();
		ledger.requireOpen(today);

		Locked invoice = invoices.lock(tenantId, invoiceId);
		Row receipt = lock(tenantId, List.of(receiptId)).stream().findFirst().orElseThrow(ReceiptService::notFound);
		if (receipt.reversed()) {
			throw new ApiException(HttpStatus.CONFLICT, "RECEIPT_REVERSED", "This receipt was reversed");
		}
		if (receipt.customerId() != null && !receipt.customerId().equals(invoice.customerId())) {
			throw new ApiException(HttpStatus.CONFLICT, "CUSTOMER_MISMATCH", "This receipt belongs to another customer");
		}
		if (amount > receipt.unapplied()) {
			throw new ApiException(HttpStatus.CONFLICT, "EXCEEDS_UNAPPLIED",
					receipt.unapplied() + " is unapplied on this receipt, " + amount + " requested");
		}
		if (amount > invoice.open()) {
			throw new ApiException(HttpStatus.CONFLICT, "EXCEEDS_OPEN_AMOUNT",
					invoice.open() + " is open on this invoice, " + amount + " requested");
		}

		insertApplication(scope, receiptId, invoiceId, amount, "MANUAL", key, hash);
		invoices.adjust(tenantId, invoiceId, amount, 0);
		setApplied(tenantId, receipt, receipt.applied() + amount, invoice.customerId());
		ledger.post(today, "Receipt " + receipt.receiptNo() + " applied to " + invoice.invoiceNo(), "RECEIPT", receipt.receiptNo(),
				List.of(Ledger.Line.debit(Ledger.ADVANCES, amount), Ledger.Line.credit(Ledger.RECEIVABLE, amount)));
		auditLog.record("RECEIPT_APPLIED", TARGET, receiptId.toString(),
				Map.of("status", status(receipt.amount(), receipt.applied())),
				Map.of("status", status(receipt.amount(), receipt.applied() + amount), "invoiceNo", invoice.invoiceNo(), "amount", amount));
		return new Posted(receiptId, false);
	}

	/**
	 * Takes {@code amount} of applied money off an invoice that is being credited, newest
	 * application first, and returns it to the receipts as unapplied credit. The caller holds the
	 * invoice lock and lowers the invoice's paid amount itself.
	 */
	void release(Locked invoice, long amount, LocalDate date) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		Map<UUID, Long> net = new LinkedHashMap<>();
		jdbc.query("""
				SELECT receipt_id, sum(amount)::bigint AS net FROM receipt_applications
				WHERE tenant_id = ? AND invoice_id = ? GROUP BY receipt_id HAVING sum(amount) > 0
				ORDER BY max(created_at) DESC, receipt_id""",
				rs -> {
					net.put(rs.getObject("receipt_id", UUID.class), rs.getLong("net"));
				}, tenantId, invoice.id());
		Map<UUID, Row> receipts = lock(tenantId, net.keySet()).stream().collect(Collectors.toMap(Row::id, Function.identity()));
		long remaining = amount;
		for (Map.Entry<UUID, Long> entry : net.entrySet()) {
			if (remaining == 0) {
				break;
			}
			Row receipt = receipts.get(entry.getKey());
			long take = Math.min(remaining, entry.getValue());
			insertApplication(scope, receipt.id(), invoice.id(), -take, "INVOICE_CREDITED", null, null);
			setApplied(tenantId, receipt, receipt.applied() - take, receipt.customerId());
			ledger.post(date, "Receipt " + receipt.receiptNo() + " released from " + invoice.invoiceNo(), "RECEIPT",
					receipt.receiptNo(), List.of(Ledger.Line.debit(Ledger.RECEIVABLE, take), Ledger.Line.credit(Ledger.ADVANCES, take)));
			auditLog.record("RECEIPT_RELEASED", TARGET, receipt.id().toString(),
					Map.of("status", status(receipt.amount(), receipt.applied())),
					Map.of("status", status(receipt.amount(), receipt.applied() - take), "invoiceNo", invoice.invoiceNo(), "amount", take));
			remaining -= take;
		}
		if (remaining != 0) {
			throw new IllegalStateException("Invoice " + invoice.invoiceNo() + " shows more paid than its applications explain");
		}
	}

	// --- Reversal -----------------------------------------------------------------------------

	/**
	 * Takes a receipt back because the deposit did not hold. Nothing is deleted: the money comes
	 * off every invoice it was applied to (they are open again by that amount), the receipt is
	 * marked reversed, and every journal entry the receipt caused gets a mirror entry dated today.
	 */
	@Transactional
	public UUID reverse(UUID receiptId, String reason) {
		UUID tenantId = TenantContext.required().tenantId();
		// What the gateway holds can only come back through the gateway; taking the receipt out of
		// the books by hand would leave the payment standing there.
		if (Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM receipts WHERE tenant_id = ? AND id = ? AND payment_attempt_id IS NOT NULL)",
				Boolean.class, tenantId, receiptId))) {
			throw new ApiException(HttpStatus.CONFLICT, "GATEWAY_RECEIPT",
					"This receipt came through the payment gateway; cancel the payment there instead");
		}
		return takeBack(receiptId, reason);
	}

	/**
	 * A payment source took back all or part of a deposit it had reported. Phase 4 has one way to
	 * take money out of the books, the full reversal, and this uses exactly that: the receipt is
	 * reversed (its invoices are open again, its entries are mirrored), and whatever the source
	 * still holds is booked as a new receipt, which goes back onto the invoice it was meant for.
	 * Returns the new receipt, or null when nothing is left.
	 *
	 * <p>Every invoice involved is locked first, in id order, like everywhere else.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public UUID replace(UUID receiptId, String reason, Deposit remainder) {
		UUID tenantId = TenantContext.required().tenantId();
		Set<UUID> invoiceIds = new java.util.TreeSet<>(jdbc.queryForList(
				"SELECT DISTINCT invoice_id FROM receipt_applications WHERE tenant_id = ? AND receipt_id = ?", UUID.class,
				tenantId, receiptId));
		if (remainder != null && remainder.invoiceId() != null) {
			invoiceIds.add(remainder.invoiceId());
		}
		invoices.lockAll(tenantId, invoiceIds);
		takeBack(receiptId, reason);
		return remainder == null ? null : book(remainder);
	}

	private UUID takeBack(UUID receiptId, String reason) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		LocalDate today = Ledger.today();
		ledger.requireOpen(today);

		// Invoices first, then the receipt: the same order in which an application takes its locks.
		List<UUID> invoiceIds = jdbc.queryForList(
				"SELECT DISTINCT invoice_id FROM receipt_applications WHERE tenant_id = ? AND receipt_id = ?", UUID.class,
				tenantId, receiptId);
		Map<UUID, Locked> locked = invoices.lockAll(tenantId, invoiceIds).stream()
				.collect(Collectors.toMap(Locked::id, Function.identity()));
		Row receipt = lock(tenantId, List.of(receiptId)).stream().findFirst().orElseThrow(ReceiptService::notFound);
		if (receipt.reversed()) {
			throw new ApiException(HttpStatus.CONFLICT, "RECEIPT_ALREADY_REVERSED", "This receipt was already reversed");
		}
		Map<UUID, Long> net = new LinkedHashMap<>();
		jdbc.query("""
				SELECT invoice_id, sum(amount)::bigint AS net FROM receipt_applications
				WHERE tenant_id = ? AND receipt_id = ? GROUP BY invoice_id HAVING sum(amount) <> 0 ORDER BY invoice_id""",
				rs -> {
					net.put(rs.getObject("invoice_id", UUID.class), rs.getLong("net"));
				}, tenantId, receiptId);
		if (!locked.keySet().containsAll(net.keySet())) {
			// An application to one more invoice was committed between the two reads above.
			throw new ApiException(HttpStatus.CONFLICT, "STALE_STATE", "The receipt was applied meanwhile; retry");
		}
		List<Map<String, Object>> reopened = new ArrayList<>();
		for (Map.Entry<UUID, Long> entry : net.entrySet()) {
			insertApplication(scope, receiptId, entry.getKey(), -entry.getValue(), "RECEIPT_REVERSED", null, null);
			invoices.adjust(tenantId, entry.getKey(), -entry.getValue(), 0);
			reopened.add(Map.of("invoiceNo", locked.get(entry.getKey()).invoiceNo(), "amount", entry.getValue()));
		}
		int updated = jdbc.update("""
				UPDATE receipts SET applied_amount = 0, status = 'REVERSED', reversed_by = ?, reversed_at = now(),
				    reversal_reason = ?, version = version + 1
				WHERE tenant_id = ? AND id = ? AND reversed_at IS NULL""", scope.userId(), reason, tenantId, receiptId);
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "RECEIPT_ALREADY_REVERSED", "This receipt was already reversed");
		}
		int mirrored = ledger.reverseAll("RECEIPT", receipt.receiptNo(), today, "Reversal of receipt " + receipt.receiptNo());

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", "REVERSED");
		after.put("reason", reason);
		after.put("reopened", reopened);
		after.put("entriesReversed", mirrored);
		auditLog.record("RECEIPT_REVERSED", TARGET, receiptId.toString(),
				Map.of("status", status(receipt.amount(), receipt.applied())), after);
		return receiptId;
	}

	// --- Reading ------------------------------------------------------------------------------

	private static final String RECEIPT_SQL = """
			SELECT r.id, r.receipt_no, r.customer_id, c.code AS customer_code, c.name AS customer_name, r.receipt_date,
			       r.value_date, r.amount, r.applied_amount, r.status, r.payer_name, r.memo, b.account_no, r.payment_attempt_id,
			       p.gateway, r.reversal_reason, r.reversed_at, r.version, r.created_at
			FROM receipts r
			LEFT JOIN bank_accounts b ON b.tenant_id = r.tenant_id AND b.id = r.bank_account_id
			LEFT JOIN payment_attempts p ON p.tenant_id = r.tenant_id AND p.id = r.payment_attempt_id
			LEFT JOIN customers c ON c.tenant_id = r.tenant_id AND c.id = r.customer_id
			WHERE r.tenant_id = ?""";

	/**
	 * Newest first. {@code unapplied} narrows the list to receipts that still hold money nobody has
	 * put on an invoice: the queue for manual matching.
	 */
	@Transactional(readOnly = true)
	public Page<Receipt> list(String status, boolean unapplied, String after, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String[] cursor = cursor(after);
		List<Receipt> rows = jdbc.query(RECEIPT_SQL + """
				\s AND (?::text IS NULL OR r.status = ?)
				  AND (NOT ? OR (r.reversed_at IS NULL AND r.applied_amount < r.amount))
				  AND (?::timestamptz IS NULL OR (r.created_at, r.id) < (?::timestamptz, ?::uuid))
				ORDER BY r.created_at DESC, r.id DESC LIMIT ?""",
				(rs, i) -> receipt(rs), tenantId, status, status, unapplied, cursor[0], cursor[0], cursor[1], limit + 1);
		return Page.of(rows, limit, r -> r.createdAt() + "," + r.id());
	}

	@Transactional(readOnly = true)
	public Receipt get(UUID id) {
		UUID tenantId = TenantContext.required().tenantId();
		Receipt receipt = jdbc.query(RECEIPT_SQL + " AND r.id = ?", (rs, i) -> receipt(rs), tenantId, id).stream().findFirst()
				.orElseThrow(ReceiptService::notFound);
		return receipt.withApplications(applications(tenantId, "a.receipt_id = ?", id));
	}

	List<Application> applications(UUID tenantId, String condition, UUID value) {
		return jdbc.query("""
				SELECT a.id, a.receipt_id, r.receipt_no, a.invoice_id, i.invoice_no, a.amount, a.reason, a.created_by, a.created_at
				FROM receipt_applications a
				JOIN receipts r ON r.tenant_id = a.tenant_id AND r.id = a.receipt_id
				JOIN invoices i ON i.tenant_id = a.tenant_id AND i.id = a.invoice_id
				WHERE a.tenant_id = ? AND\s""" + condition + " ORDER BY a.created_at, a.id",
				(rs, i) -> new Application(rs.getObject("id", UUID.class), rs.getObject("receipt_id", UUID.class),
						rs.getString("receipt_no"), rs.getObject("invoice_id", UUID.class), rs.getString("invoice_no"),
						rs.getLong("amount"), rs.getString("reason"), rs.getObject("created_by", UUID.class),
						rs.getTimestamp("created_at").toInstant()),
				tenantId, value);
	}

	private static Receipt receipt(java.sql.ResultSet rs) throws java.sql.SQLException {
		long amount = rs.getLong("amount");
		long applied = rs.getLong("applied_amount");
		boolean reversed = rs.getTimestamp("reversed_at") != null;
		return new Receipt(rs.getObject("id", UUID.class), rs.getString("receipt_no"), rs.getObject("customer_id", UUID.class),
				rs.getString("customer_code"), rs.getString("customer_name"), rs.getObject("receipt_date", LocalDate.class),
				rs.getObject("value_date", LocalDate.class), amount, applied, reversed ? 0 : amount - applied, rs.getString("status"),
				rs.getString("payer_name"), rs.getString("memo"), rs.getString("gateway") == null ? "BANK" : rs.getString("gateway"),
				rs.getString("account_no"), rs.getObject("payment_attempt_id", UUID.class), rs.getString("reversal_reason"),
				reversed ? rs.getTimestamp("reversed_at").toInstant() : null, rs.getInt("version"),
				rs.getTimestamp("created_at").toInstant(), List.of());
	}

	/** Splits a "time,id" cursor; both parts are null when there is none. */
	static String[] cursor(String after) {
		if (after == null || after.isBlank()) {
			return new String[] {null, null};
		}
		int comma = after.indexOf(',');
		try {
			return new String[] {Instant.parse(after.substring(0, Math.max(comma, 0))).toString(),
					UUID.fromString(after.substring(comma + 1)).toString()};
		} catch (DateTimeParseException | IllegalArgumentException e) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Malformed cursor");
		}
	}

	// --- Helpers ------------------------------------------------------------------------------

	static ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "RECEIPT_NOT_FOUND", "No such receipt in this tenant");
	}

	static String status(long amount, long applied) {
		return applied == amount ? "APPLIED" : applied > 0 ? "PARTIALLY_APPLIED" : "UNMATCHED";
	}

	/** Locks the given receipts in id order. */
	private List<Row> lock(UUID tenantId, java.util.Collection<UUID> receiptIds) {
		if (receiptIds.isEmpty()) {
			return List.of();
		}
		List<Object> args = new ArrayList<>();
		args.add(tenantId);
		args.addAll(receiptIds);
		return jdbc.query("SELECT id, receipt_no, customer_id, amount, applied_amount, reversed_at IS NOT NULL AS reversed"
				+ " FROM receipts WHERE tenant_id = ? AND id IN (" + Sql.placeholders(receiptIds.size()) + ") ORDER BY id FOR UPDATE",
				(rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("receipt_no"), rs.getObject("customer_id", UUID.class),
						rs.getLong("amount"), rs.getLong("applied_amount"), rs.getBoolean("reversed")),
				args.toArray());
	}

	private void setApplied(UUID tenantId, Row receipt, long applied, UUID customerId) {
		int updated = jdbc.update("""
				UPDATE receipts SET applied_amount = ?, status = ?, customer_id = ?, version = version + 1
				WHERE tenant_id = ? AND id = ? AND reversed_at IS NULL""",
				applied, status(receipt.amount(), applied), customerId, tenantId, receipt.id());
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_STATE", "The receipt changed; reload and retry");
		}
	}

	private void insertApplication(TenantContext.Scope scope, UUID receiptId, UUID invoiceId, long amount, String reason,
			UUID key, String hash) {
		jdbc.update("""
				INSERT INTO receipt_applications (tenant_id, receipt_id, invoice_id, amount, reason, idempotency_key, request_hash,
				    created_by, request_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
				scope.tenantId(), receiptId, invoiceId, amount, reason, key, hash, scope.userId(), RequestIdFilter.current());
	}
}
