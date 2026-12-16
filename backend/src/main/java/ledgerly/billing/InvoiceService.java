package ledgerly.billing;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.billing.InvoiceStore.Locked;
import ledgerly.billing.ReceiptService.Application;
import ledgerly.ledger.Ledger;
import ledgerly.platform.ApiException;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.Idempotency;
import ledgerly.platform.Page;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Invoices. An invoice bills what an order has shipped and not yet billed, and posts its journal
 * entry (Dr receivables / Cr sales revenue / Cr VAT payable) in the same transaction.
 *
 * <p><b>Tax.</b> The order fixed its tax when it was written. Invoices share that amount out
 * cumulatively: after each invoice, the order's invoices together carry the share of the order's
 * tax that belongs to the subtotal invoiced so far, rounded half up, and the new invoice takes the
 * difference to what the earlier ones carry. When the whole order is invoiced the share is the
 * order's tax itself, so the last invoice absorbs whatever rounding left over and the invoice
 * taxes add up to the order's tax exactly.
 *
 * <p><b>What can be invoiced</b> per order line is shipped − invoiced − (returned − credited):
 * units that left, are not on a standing invoice, and did not come back uninvoiced.
 */
@Service
public class InvoiceService {
	public static final String TARGET = "INVOICE";
	private static final String ORDER_TARGET = "SALES_ORDER";
	private static final Set<String> INVOICEABLE = Set.of("PARTIALLY_SHIPPED", "SHIPPED", "CLOSED");

	public record InvoiceLine(UUID id, UUID orderLineId, String sku, String itemName, String unit, long quantity,
			long unitPrice, long lineTotal, long creditedQty) {}

	public record CreditNote(UUID id, String creditNo, String kind, String reason, LocalDate creditDate, long subtotal, long tax,
			long total, String returnNo, Instant createdAt) {}

	public record Invoice(UUID id, String invoiceNo, UUID orderId, String orderNo, UUID customerId, String customerCode,
			String customerName, LocalDate invoiceDate, LocalDate dueDate, String currency, long subtotal, long tax, long total, long paidAmount,
			long creditedAmount, long openAmount, String status, UUID createdBy, Instant createdAt, List<InvoiceLine> lines,
			List<CreditNote> creditNotes, List<Application> applications) {}

	public record InvoiceSummary(UUID id, String invoiceNo, UUID orderId, String orderNo, UUID customerId, String customerCode,
			String customerName, LocalDate invoiceDate, LocalDate dueDate, String currency, long total, long paidAmount, long creditedAmount,
			long openAmount, String status, Instant createdAt) {}

	/** {@code replayed} is true when the key had been used before and nothing was posted this time. */
	public record Posted(UUID invoiceId, boolean replayed) {}

	private record Billable(UUID orderLineId, long quantity, long unitPrice) {}

	private final JdbcTemplate jdbc;
	private final InvoiceStore invoices;
	private final CreditNotes creditNotes;
	private final ReceiptService receipts;
	private final Ledger ledger;
	private final DocumentNumbers numbers;
	private final Idempotency idempotency;
	private final AuditLog auditLog;

	InvoiceService(JdbcTemplate jdbc, InvoiceStore invoices, CreditNotes creditNotes, ReceiptService receipts, Ledger ledger,
			DocumentNumbers numbers, Idempotency idempotency, AuditLog auditLog) {
		this.jdbc = jdbc;
		this.invoices = invoices;
		this.creditNotes = creditNotes;
		this.receipts = receipts;
		this.ledger = ledger;
		this.numbers = numbers;
		this.idempotency = idempotency;
		this.auditLog = auditLog;
	}

	// --- Posting ------------------------------------------------------------------------------

	/**
	 * Invoices everything the order has shipped and not yet invoiced, as one invoice. The order row
	 * is locked first, so concurrent calls for one order run one after another: the first bills
	 * the quantity, the others find nothing left and are refused. A repeated call with the same key
	 * returns the invoice that key posted.
	 *
	 * @param requestedDate the invoice date, or null for today; never in the future
	 */
	@Transactional
	public Posted create(UUID orderId, LocalDate requestedDate, UUID key) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		LocalDate today = Ledger.today();
		LocalDate date = requestedDate == null ? today : requestedDate;
		if (date.isAfter(today) || date.getYear() < 1900) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "The invoice date cannot be in the future");
		}
		String hash = Idempotency.hash(List.of("INVOICE", orderId.toString(), String.valueOf(requestedDate)));
		idempotency.lock("invoice", key);
		Optional<Map<String, Object>> earlier = jdbc.queryForList(
				"SELECT id, request_hash FROM invoices WHERE tenant_id = ? AND idempotency_key = ?", tenantId, key).stream().findFirst();
		if (earlier.isPresent()) {
			if (!hash.equals(earlier.get().get("request_hash"))) {
				throw Idempotency.conflict();
			}
			return new Posted((UUID) earlier.get().get("id"), true);
		}
		ledger.requireOpen(date);

		Map<String, Object> order = jdbc.queryForList("""
				SELECT order_no, status, customer_id, currency, subtotal, tax FROM sales_orders
				WHERE tenant_id = ? AND id = ? FOR UPDATE""", tenantId, orderId).stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "No such order in this tenant"));
		String orderStatus = (String) order.get("status");
		if (!INVOICEABLE.contains(orderStatus)) {
			throw new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_INVOICE", "Nothing has been shipped on this order");
		}
		List<Billable> billable = jdbc.query("""
				SELECT id, unit_price, shipped_qty - invoiced_qty - (returned_qty - credited_qty) AS quantity
				FROM sales_order_lines WHERE tenant_id = ? AND order_id = ? ORDER BY line_no""",
				(rs, i) -> new Billable(rs.getObject("id", UUID.class), rs.getLong("quantity"), rs.getLong("unit_price")),
				tenantId, orderId).stream().filter(line -> line.quantity() > 0).toList();
		long subtotal = billable.stream().mapToLong(line -> line.quantity() * line.unitPrice()).sum();
		if (subtotal == 0) {
			throw new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_INVOICE", "Everything shipped on this order is already invoiced");
		}

		// What the order's invoices carry so far, not counting what a void took back.
		Map<String, Object> standing = jdbc.queryForMap("""
				SELECT (SELECT coalesce(sum(subtotal), 0) FROM invoices WHERE tenant_id = ? AND order_id = ?)
				     - (SELECT coalesce(sum(c.subtotal), 0) FROM credit_notes c
				        JOIN invoices i ON i.tenant_id = c.tenant_id AND i.id = c.invoice_id
				        WHERE c.tenant_id = ? AND i.order_id = ? AND c.kind = 'VOID') AS subtotal,
				       (SELECT coalesce(sum(tax), 0) FROM invoices WHERE tenant_id = ? AND order_id = ?)
				     - (SELECT coalesce(sum(c.tax), 0) FROM credit_notes c
				        JOIN invoices i ON i.tenant_id = c.tenant_id AND i.id = c.invoice_id
				        WHERE c.tenant_id = ? AND i.order_id = ? AND c.kind = 'VOID') AS tax""",
				tenantId, orderId, tenantId, orderId, tenantId, orderId, tenantId, orderId);
		long standingSubtotal = ((Number) standing.get("subtotal")).longValue();
		long standingTax = ((Number) standing.get("tax")).longValue();
		long orderSubtotal = ((Number) order.get("subtotal")).longValue();
		long orderTax = ((Number) order.get("tax")).longValue();
		long tax = Math.max(0, InvoiceStore.share(orderTax, standingSubtotal + subtotal, orderSubtotal) - standingTax);
		long total = subtotal + tax;

		String invoiceNo = numbers.next("IV");
		UUID invoiceId = jdbc.queryForObject("""
				INSERT INTO invoices (tenant_id, invoice_no, order_id, customer_id, invoice_date, due_date, currency, subtotal, tax,
				    total, idempotency_key, request_hash, created_by, request_id)
				SELECT ?, ?, ?, c.id, ?, ?::date + c.payment_terms_days, ?, ?, ?, ?, ?, ?, ?, ?
				FROM customers c WHERE c.tenant_id = ? AND c.id = ? RETURNING id""",
				UUID.class, tenantId, invoiceNo, orderId, date, date, order.get("currency"), subtotal, tax, total,
				key, hash, scope.userId(), RequestIdFilter.current(), tenantId, order.get("customer_id"));
		jdbc.batchUpdate("""
				INSERT INTO invoice_lines (tenant_id, invoice_id, order_id, order_line_id, quantity, unit_price, line_total)
				VALUES (?, ?, ?, ?, ?, ?, ?)""",
				billable.stream().map(line -> new Object[] {tenantId, invoiceId, orderId, line.orderLineId(), line.quantity(),
						line.unitPrice(), line.quantity() * line.unitPrice()}).toList());
		jdbc.batchUpdate("UPDATE sales_order_lines SET invoiced_qty = invoiced_qty + ? WHERE tenant_id = ? AND id = ?",
				billable.stream().map(line -> new Object[] {line.quantity(), tenantId, line.orderLineId()}).toList());
		ledger.post(date, "Invoice " + invoiceNo + " for " + order.get("order_no"), "INVOICE", invoiceNo, List.of(
				Ledger.Line.debit(Ledger.RECEIVABLE, total),
				Ledger.Line.credit(Ledger.REVENUE, subtotal),
				Ledger.Line.credit(Ledger.VAT_PAYABLE, tax)));

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", "OPEN");
		after.put("documentNo", invoiceNo);
		after.put("invoiceDate", date.toString());
		after.put("subtotal", subtotal);
		after.put("tax", tax);
		after.put("total", total);
		auditLog.record("INVOICE_POSTED", TARGET, invoiceId.toString(), null, after);
		// The same fact on the order, so that the order's timeline shows it.
		auditLog.record("ORDER_INVOICED", ORDER_TARGET, orderId.toString(), Map.of("status", orderStatus),
				Map.of("status", orderStatus, "documentNo", invoiceNo, "total", total));
		return new Posted(invoiceId, false);
	}

	/**
	 * Voids an invoice by crediting everything on it that has not been credited yet. The invoice
	 * keeps its amounts and its entry; the credit note and its entry are dated today, whatever
	 * period the invoice sits in. The units become invoiceable again, and money that had been
	 * applied goes back to its receipts as unapplied credit.
	 */
	@Transactional
	public UUID voidInvoice(UUID invoiceId, String reason) {
		UUID tenantId = TenantContext.required().tenantId();
		LocalDate today = Ledger.today();
		ledger.requireOpen(today);
		UUID orderId = invoices.orderOf(tenantId, invoiceId).orElseThrow(InvoiceStore::notFound);
		jdbc.queryForList("SELECT 1 FROM sales_orders WHERE tenant_id = ? AND id = ? FOR UPDATE", tenantId, orderId);
		Locked invoice = invoices.lock(tenantId, invoiceId);
		if (invoice.credited() == invoice.total()) {
			throw new ApiException(HttpStatus.CONFLICT, "INVOICE_ALREADY_VOID", "This invoice is already void");
		}
		List<Object[]> orderLines = new ArrayList<>();
		List<CreditNotes.Line> lines = jdbc.query("""
				SELECT id, order_line_id, quantity - credited_qty AS quantity, unit_price FROM invoice_lines
				WHERE tenant_id = ? AND invoice_id = ? AND quantity > credited_qty""",
				(rs, i) -> {
					orderLines.add(new Object[] {rs.getLong("quantity"), tenantId, rs.getObject("order_line_id", UUID.class)});
					return new CreditNotes.Line(rs.getObject("id", UUID.class), rs.getLong("quantity"),
							rs.getLong("quantity") * rs.getLong("unit_price"));
				}, tenantId, invoiceId);
		creditNotes.credit(invoice, "VOID", null, reason, lines, today);
		jdbc.batchUpdate("UPDATE sales_order_lines SET invoiced_qty = invoiced_qty - ? WHERE tenant_id = ? AND id = ?", orderLines);
		return invoiceId;
	}

	// --- Reading ------------------------------------------------------------------------------

	private static final String SUMMARY_SQL = """
			SELECT i.id, i.invoice_no, i.order_id, o.order_no, i.customer_id, c.code AS customer_code, c.name AS customer_name,
			       i.invoice_date, i.due_date, i.currency, i.subtotal, i.tax, i.total, i.paid_amount, i.credited_amount, i.status,
			       i.created_by, i.created_at
			FROM invoices i
			JOIN sales_orders o ON o.tenant_id = i.tenant_id AND o.id = i.order_id
			JOIN customers c ON c.tenant_id = i.tenant_id AND c.id = i.customer_id
			WHERE i.tenant_id = ?""";

	/** Newest first. {@code open} narrows the list to invoices that still owe something. */
	@Transactional(readOnly = true)
	public Page<InvoiceSummary> list(String status, UUID orderId, UUID customerId, boolean open, String after, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String[] cursor = ReceiptService.cursor(after);
		String order = orderId == null ? null : orderId.toString();
		String customer = customerId == null ? null : customerId.toString();
		List<InvoiceSummary> rows = jdbc.query(SUMMARY_SQL + """
				\s AND (?::text IS NULL OR i.status = ?)
				  AND (?::uuid IS NULL OR i.order_id = ?::uuid)
				  AND (?::uuid IS NULL OR i.customer_id = ?::uuid)
				  AND (NOT ? OR i.paid_amount + i.credited_amount < i.total)
				  AND (?::timestamptz IS NULL OR (i.created_at, i.id) < (?::timestamptz, ?::uuid))
				ORDER BY i.created_at DESC, i.id DESC LIMIT ?""",
				(rs, i) -> new InvoiceSummary(rs.getObject("id", UUID.class), rs.getString("invoice_no"),
						rs.getObject("order_id", UUID.class), rs.getString("order_no"), rs.getObject("customer_id", UUID.class),
						rs.getString("customer_code"), rs.getString("customer_name"), rs.getObject("invoice_date", LocalDate.class),
						rs.getObject("due_date", LocalDate.class), rs.getString("currency"), rs.getLong("total"), rs.getLong("paid_amount"), rs.getLong("credited_amount"),
						rs.getLong("total") - rs.getLong("paid_amount") - rs.getLong("credited_amount"), rs.getString("status"),
						rs.getTimestamp("created_at").toInstant()),
				tenantId, status, status, order, order, customer, customer, open, cursor[0], cursor[0], cursor[1], limit + 1);
		return Page.of(rows, limit, i -> i.createdAt() + "," + i.id());
	}

	/** The invoice with its lines, its credit notes and every application of money to it. */
	@Transactional(readOnly = true)
	public Invoice get(UUID id) {
		UUID tenantId = TenantContext.required().tenantId();
		List<InvoiceLine> lines = jdbc.query("""
				SELECT il.id, il.order_line_id, ol.sku, ol.item_name, ol.unit, il.quantity, il.unit_price, il.line_total, il.credited_qty
				FROM invoice_lines il
				JOIN sales_order_lines ol ON ol.tenant_id = il.tenant_id AND ol.id = il.order_line_id
				WHERE il.tenant_id = ? AND il.invoice_id = ? ORDER BY ol.line_no""",
				(rs, i) -> new InvoiceLine(rs.getObject("id", UUID.class), rs.getObject("order_line_id", UUID.class),
						rs.getString("sku"), rs.getString("item_name"), rs.getString("unit"), rs.getLong("quantity"),
						rs.getLong("unit_price"), rs.getLong("line_total"), rs.getLong("credited_qty")),
				tenantId, id);
		List<CreditNote> credits = jdbc.query("""
				SELECT n.id, n.credit_no, n.kind, n.reason, n.credit_date, n.subtotal, n.tax, n.total, r.return_no, n.created_at
				FROM credit_notes n LEFT JOIN sales_returns r ON r.tenant_id = n.tenant_id AND r.id = n.sales_return_id
				WHERE n.tenant_id = ? AND n.invoice_id = ? ORDER BY n.created_at, n.credit_no""",
				(rs, i) -> new CreditNote(rs.getObject("id", UUID.class), rs.getString("credit_no"), rs.getString("kind"),
						rs.getString("reason"), rs.getObject("credit_date", LocalDate.class), rs.getLong("subtotal"), rs.getLong("tax"),
						rs.getLong("total"), rs.getString("return_no"), rs.getTimestamp("created_at").toInstant()),
				tenantId, id);
		List<Application> applications = receipts.applications(tenantId, "a.invoice_id = ?", id);
		return jdbc.query(SUMMARY_SQL + " AND i.id = ?",
				(rs, i) -> new Invoice(rs.getObject("id", UUID.class), rs.getString("invoice_no"), rs.getObject("order_id", UUID.class),
						rs.getString("order_no"), rs.getObject("customer_id", UUID.class), rs.getString("customer_code"),
						rs.getString("customer_name"), rs.getObject("invoice_date", LocalDate.class), rs.getObject("due_date", LocalDate.class),
						rs.getString("currency"), rs.getLong("subtotal"), rs.getLong("tax"), rs.getLong("total"), rs.getLong("paid_amount"),
						rs.getLong("credited_amount"), rs.getLong("total") - rs.getLong("paid_amount") - rs.getLong("credited_amount"),
						rs.getString("status"), rs.getObject("created_by", UUID.class), rs.getTimestamp("created_at").toInstant(), lines,
						credits, applications),
				tenantId, id).stream().findFirst().orElseThrow(InvoiceStore::notFound);
	}
}
