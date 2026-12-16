package ledgerly.billing;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.billing.InvoiceStore.Locked;
import ledgerly.ledger.Ledger;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Credit notes: the only way an invoice gets smaller. The invoice's own amounts are never
 * touched; a credit note is a document of its own with an entry in the opposite direction
 * (Dr sales returns, Dr VAT payable / Cr receivables), and the invoice only counts how much of it
 * has been credited.
 *
 * <p>If the invoice had already been paid beyond what remains after the credit, the surplus comes
 * off the invoice and goes back to the receipts it came from as the customer's unapplied credit.
 *
 * <p>Tax on a credit note follows the same cumulative rule as on invoices: the credit notes of an
 * invoice together carry the share of the invoice's tax that belongs to the credited part of its
 * subtotal, so an invoice credited in full has had exactly its own tax credited.
 */
@Component
public class CreditNotes {
	record Line(UUID invoiceLineId, long quantity, long amount) {}

	record Posted(UUID id, String creditNo, long total) {}

	private final JdbcTemplate jdbc;
	private final InvoiceStore invoices;
	private final ReceiptService receipts;
	private final Ledger ledger;
	private final DocumentNumbers numbers;
	private final AuditLog auditLog;

	CreditNotes(JdbcTemplate jdbc, InvoiceStore invoices, ReceiptService receipts, Ledger ledger, DocumentNumbers numbers,
			AuditLog auditLog) {
		this.jdbc = jdbc;
		this.invoices = invoices;
		this.receipts = receipts;
		this.ledger = ledger;
		this.numbers = numbers;
		this.auditLog = auditLog;
	}

	/**
	 * Called by the return while it holds the order lock. A returned unit that was never invoiced
	 * needs no credit: it will simply not be invoiced. So a return first uses up the line's shipped
	 * but uninvoiced quantity, and only the rest is credited, against the line's invoices from the
	 * newest back. One credit note is posted per invoice touched.
	 *
	 * @param returned order line id to the quantity this return takes back; the order lines do not
	 *        count it in {@code returned_qty} yet
	 * @return order line id to the quantity that was credited, for the caller to count on the order
	 *         line together with the return itself
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Map<UUID, Long> forReturn(UUID orderId, UUID returnId, String returnNo, String reason, Map<UUID, Long> returned) {
		UUID tenantId = TenantContext.required().tenantId();
		Map<UUID, Long> toCredit = new LinkedHashMap<>();
		jdbc.query("""
				SELECT id, shipped_qty, invoiced_qty, returned_qty, credited_qty FROM sales_order_lines
				WHERE tenant_id = ? AND order_id = ? ORDER BY line_no""",
				rs -> {
					UUID lineId = rs.getObject("id", UUID.class);
					long now = returned.getOrDefault(lineId, 0L);
					long returnedBefore = rs.getLong("returned_qty");
					long neverInvoiced = rs.getLong("shipped_qty") - rs.getLong("invoiced_qty")
							- (returnedBefore - rs.getLong("credited_qty"));
					long credit = now - Math.max(neverInvoiced, 0);
					if (credit > 0) {
						toCredit.put(lineId, credit);
					}
				}, tenantId, orderId);
		if (toCredit.isEmpty()) {
			return toCredit;
		}
		LocalDate today = Ledger.today();
		ledger.requireOpen(today);

		// Invoice id to the lines to credit on it. Stable while the order lock is held: every
		// operation that credits an invoice of this order takes that lock first.
		Map<UUID, List<Line>> perInvoice = new TreeMap<>();
		Map<UUID, Long> remaining = new LinkedHashMap<>(toCredit);
		jdbc.query("""
				SELECT il.id, il.invoice_id, il.order_line_id, il.quantity - il.credited_qty AS creditable, il.unit_price
				FROM invoice_lines il JOIN invoices i ON i.tenant_id = il.tenant_id AND i.id = il.invoice_id
				WHERE il.tenant_id = ? AND il.order_id = ? AND il.quantity > il.credited_qty
				ORDER BY i.created_at DESC, i.id DESC""",
				rs -> {
					UUID orderLineId = rs.getObject("order_line_id", UUID.class);
					long take = Math.min(remaining.getOrDefault(orderLineId, 0L), rs.getLong("creditable"));
					if (take > 0) {
						remaining.merge(orderLineId, -take, Long::sum);
						perInvoice.computeIfAbsent(rs.getObject("invoice_id", UUID.class), id -> new ArrayList<>())
								.add(new Line(rs.getObject("id", UUID.class), take, take * rs.getLong("unit_price")));
					}
				}, tenantId, orderId);
		if (remaining.values().stream().anyMatch(left -> left != 0)) {
			throw new IllegalStateException("Order " + orderId + " counts more invoiced units than its invoices hold");
		}
		for (Locked invoice : invoices.lockAll(tenantId, perInvoice.keySet())) {
			credit(invoice, "RETURN", returnId, reason + " (" + returnNo + ")", perInvoice.get(invoice.id()), today);
		}
		return toCredit;
	}

	/**
	 * Posts one credit note against a locked invoice and returns it, or null when the lines carry
	 * no value (goods priced at zero), in which case only the quantities are counted.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	Posted credit(Locked invoice, String kind, UUID returnId, String reason, List<Line> lines, LocalDate date) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		jdbc.batchUpdate("UPDATE invoice_lines SET credited_qty = credited_qty + ? WHERE tenant_id = ? AND id = ?",
				lines.stream().map(line -> new Object[] {line.quantity(), tenantId, line.invoiceLineId()}).toList());

		Map<String, Object> earlier = jdbc.queryForMap("""
				SELECT coalesce(sum(subtotal), 0)::bigint AS subtotal, coalesce(sum(tax), 0)::bigint AS tax
				FROM credit_notes WHERE tenant_id = ? AND invoice_id = ?""", tenantId, invoice.id());
		long earlierSubtotal = ((Number) earlier.get("subtotal")).longValue();
		long earlierTax = ((Number) earlier.get("tax")).longValue();
		long subtotal = lines.stream().mapToLong(Line::amount).sum();
		long tax = Math.max(0, InvoiceStore.share(invoice.tax(), earlierSubtotal + subtotal, invoice.subtotal()) - earlierTax);
		long total = subtotal + tax;
		if (total == 0) {
			return null;
		}

		// Money applied beyond what the invoice still owes after this credit goes back to its receipts.
		long surplus = Math.max(0, total - invoice.open());
		if (surplus > 0) {
			receipts.release(invoice, surplus, date);
		}
		invoices.adjust(tenantId, invoice.id(), -surplus, total);

		String creditNo = numbers.next("CN");
		UUID id = jdbc.queryForObject("""
				INSERT INTO credit_notes (tenant_id, credit_no, invoice_id, kind, sales_return_id, reason, credit_date, subtotal, tax,
				    total, created_by, request_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
				UUID.class, tenantId, creditNo, invoice.id(), kind, returnId, reason.length() > 200 ? reason.substring(0, 200) : reason,
				date, subtotal, tax, total, scope.userId(), RequestIdFilter.current());
		jdbc.batchUpdate("""
				INSERT INTO credit_note_lines (tenant_id, credit_note_id, invoice_id, invoice_line_id, quantity, amount)
				VALUES (?, ?, ?, ?, ?, ?)""",
				lines.stream().map(line -> new Object[] {tenantId, id, invoice.id(), line.invoiceLineId(), line.quantity(), line.amount()})
						.toList());
		ledger.post(date, "Credit note " + creditNo + " for " + invoice.invoiceNo(), "CREDIT_NOTE", creditNo, List.of(
				Ledger.Line.debit(Ledger.SALES_RETURNS, subtotal),
				Ledger.Line.debit(Ledger.VAT_PAYABLE, tax),
				Ledger.Line.credit(Ledger.RECEIVABLE, total)));

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("documentNo", creditNo);
		after.put("kind", kind);
		after.put("reason", reason);
		after.put("total", total);
		after.put("releasedToCustomerCredit", surplus);
		after.put("credited", invoice.credited() + total);
		auditLog.record("VOID".equals(kind) ? "INVOICE_VOIDED" : "INVOICE_CREDITED", InvoiceService.TARGET, invoice.id().toString(),
				Map.of("credited", invoice.credited(), "paid", invoice.paid()), after);
		return new Posted(id, creditNo, total);
	}
}
