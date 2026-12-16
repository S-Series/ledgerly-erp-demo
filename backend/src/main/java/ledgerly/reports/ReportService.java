package ledgerly.reports;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import ledgerly.ledger.Ledger;
import ledgerly.platform.ApiException;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Three read-only reports. Each is computed from the documents (invoices, applications, credit
 * notes, stock balances, shipments, receipts), not from the journal, so that a test can hold it
 * against the journal and the stock ledger and find the same figures there.
 *
 * <p>Days and months are those of Asia/Seoul, the zone {@link Ledger#today()} uses.
 */
@Service
public class ReportService {
	private static final String ZONE = "Asia/Seoul";

	public record AgingRow(UUID customerId, String customerCode, String customerName, int invoices, LocalDate oldestDueDate,
			long current, long days1to30, long days31to60, long days61to90, long over90, long total) {}

	/**
	 * {@code ledgerBalance} is the receivables account (1200) on the same date and {@code difference}
	 * is what the report has more than the ledger; it is zero unless something is broken.
	 */
	public record Aging(LocalDate asOf, List<AgingRow> customers, long current, long days1to30, long days31to60, long days61to90,
			long over90, long total, long ledgerBalance, long difference) {}

	public record StockRow(UUID itemId, String sku, String name, String unit, long onHand, long reserved, long available,
			long standardCost, long unitPrice, long costValue, long saleValue) {}

	public record Stock(UUID warehouseId, String method, List<StockRow> items, long onHand, long reserved, long costValue,
			long saleValue, int itemsWithoutCost) {}

	public record SalesMonth(String month, int orders, long ordered, long shippedQuantity, long shipped, long returned, int invoices,
			long invoiced, long credited, long collected, long collectionsReversed) {}

	public record MonthlySales(String from, String to, List<SalesMonth> months) {}

	private final JdbcTemplate jdbc;

	ReportService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * What every customer owed on {@code asOf}, by how long it had been due on that day.
	 *
	 * <p>An invoice counts from its invoice date, a credit note from its credit date, and money
	 * applied from the date of the journal entry that moved it out of receivables: the deposit's
	 * date when the deposit was matched on arrival, otherwise the day the application was made.
	 * Those are the dates the journal uses, which is why the total equals account 1200 on any day.
	 * Deposits that are not applied to an invoice are not here; they are advances (2200).
	 */
	@Transactional(readOnly = true)
	public Aging arAging(LocalDate requested) {
		UUID tenantId = TenantContext.required().tenantId();
		LocalDate asOf = requested == null ? Ledger.today() : requested;
		List<AgingRow> rows = jdbc.query("""
				WITH applied AS (
				    SELECT a.invoice_id, sum(a.amount) AS amount
				    FROM receipt_applications a JOIN receipts r ON r.tenant_id = a.tenant_id AND r.id = a.receipt_id
				    WHERE a.tenant_id = ?
				      AND CASE WHEN a.reason = 'AUTO_MATCH' THEN r.receipt_date ELSE (a.created_at AT TIME ZONE '%1$s')::date END <= ?
				    GROUP BY a.invoice_id),
				credited AS (
				    SELECT invoice_id, sum(total) AS amount FROM credit_notes WHERE tenant_id = ? AND credit_date <= ? GROUP BY invoice_id),
				open AS (
				    SELECT i.customer_id, i.due_date, ?::date - i.due_date AS overdue,
				           CASE WHEN i.invoice_date <= ? THEN i.total ELSE 0 END - coalesce(a.amount, 0) - coalesce(n.amount, 0) AS amount
				    FROM invoices i LEFT JOIN applied a ON a.invoice_id = i.id LEFT JOIN credited n ON n.invoice_id = i.id
				    WHERE i.tenant_id = ?)
				SELECT c.id, c.code, c.name, count(*) AS invoices, min(o.due_date) AS oldest,
				       coalesce(sum(o.amount) FILTER (WHERE o.overdue <= 0), 0) AS current,
				       coalesce(sum(o.amount) FILTER (WHERE o.overdue BETWEEN 1 AND 30), 0) AS d30,
				       coalesce(sum(o.amount) FILTER (WHERE o.overdue BETWEEN 31 AND 60), 0) AS d60,
				       coalesce(sum(o.amount) FILTER (WHERE o.overdue BETWEEN 61 AND 90), 0) AS d90,
				       coalesce(sum(o.amount) FILTER (WHERE o.overdue > 90), 0) AS older,
				       sum(o.amount) AS total
				FROM open o JOIN customers c ON c.tenant_id = ? AND c.id = o.customer_id
				WHERE o.amount <> 0
				GROUP BY c.id, c.code, c.name ORDER BY sum(o.amount) DESC, c.code""".formatted(ZONE),
				(rs, i) -> new AgingRow(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getInt("invoices"),
						rs.getObject("oldest", LocalDate.class), rs.getLong("current"), rs.getLong("d30"), rs.getLong("d60"), rs.getLong("d90"),
						rs.getLong("older"), rs.getLong("total")),
				tenantId, asOf, tenantId, asOf, asOf, asOf, tenantId, tenantId);
		long ledger = jdbc.queryForObject("""
				SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l
				JOIN journal_entries e ON e.tenant_id = l.tenant_id AND e.id = l.entry_id
				WHERE l.tenant_id = ? AND l.account_code = ? AND e.entry_date <= ?""", Long.class, tenantId, Ledger.RECEIVABLE, asOf);
		long current = rows.stream().mapToLong(AgingRow::current).sum();
		long d30 = rows.stream().mapToLong(AgingRow::days1to30).sum();
		long d60 = rows.stream().mapToLong(AgingRow::days31to60).sum();
		long d90 = rows.stream().mapToLong(AgingRow::days61to90).sum();
		long older = rows.stream().mapToLong(AgingRow::over90).sum();
		long total = current + d30 + d60 + d90 + older;
		return new Aging(asOf, rows, current, d30, d60, d90, older, total, ledger, total - ledger);
	}

	/**
	 * What is in stock now and what it is worth.
	 *
	 * <p><b>Valuation.</b> Quantity on hand times the item's standard cost, a figure kept on the
	 * item by hand. It is not a moving average and not FIFO: receipts carry no purchase price, so
	 * there is nothing to average. The ledger has no inventory account and nothing posts cost of
	 * goods sold, so this value appears in no journal entry and cannot be tied to the books; only
	 * the quantities tie, to the stock movements. Items with a standard cost of zero are counted
	 * in {@code itemsWithoutCost} and add nothing to the value. There is no as-of date: this is
	 * the stock at the moment of asking.
	 */
	@Transactional(readOnly = true)
	public Stock stock(UUID warehouseId) {
		UUID tenantId = TenantContext.required().tenantId();
		if (warehouseId != null && jdbc.queryForObject("SELECT count(*) FROM warehouses WHERE tenant_id = ? AND id = ?", Integer.class,
				tenantId, warehouseId) == 0) {
			throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such warehouse");
		}
		List<StockRow> rows = jdbc.query("""
				SELECT i.id, i.sku, i.name, i.unit, i.standard_cost, i.unit_price, sum(b.on_hand) AS on_hand, sum(b.reserved) AS reserved
				FROM stock_balances b JOIN items i ON i.tenant_id = b.tenant_id AND i.id = b.item_id
				WHERE b.tenant_id = ? AND (?::uuid IS NULL OR b.warehouse_id = ?::uuid)
				GROUP BY i.id, i.sku, i.name, i.unit, i.standard_cost, i.unit_price
				HAVING sum(b.on_hand) <> 0 OR sum(b.reserved) <> 0
				ORDER BY i.sku""",
				(rs, i) -> new StockRow(rs.getObject("id", UUID.class), rs.getString("sku"), rs.getString("name"), rs.getString("unit"),
						rs.getLong("on_hand"), rs.getLong("reserved"), rs.getLong("on_hand") - rs.getLong("reserved"), rs.getLong("standard_cost"),
						rs.getLong("unit_price"), Math.multiplyExact(rs.getLong("on_hand"), rs.getLong("standard_cost")),
						Math.multiplyExact(rs.getLong("on_hand"), rs.getLong("unit_price"))),
				tenantId, warehouseId, warehouseId);
		return new Stock(warehouseId, "STANDARD_COST", rows, rows.stream().mapToLong(StockRow::onHand).sum(),
				rows.stream().mapToLong(StockRow::reserved).sum(), rows.stream().mapToLong(StockRow::costValue).sum(),
				rows.stream().mapToLong(StockRow::saleValue).sum(),
				(int) rows.stream().filter(row -> row.standardCost() == 0 && row.onHand() > 0).count());
	}

	/**
	 * Sales by month, at most 36 months, the last twelve by default.
	 *
	 * <ul>
	 * <li>ordered: orders written in the month that were not cancelled, tax included
	 * <li>shipped, returned: goods that left or came back in the month at the order's unit price, without tax
	 * <li>invoiced, credited: invoices by invoice date and credit notes by credit date, tax included
	 * <li>collected: deposits and gateway payments by receipt date; collectionsReversed: receipts taken back in the month
	 * </ul>
	 * The four amounts on the money side are the month's movement on the revenue, tax and cash
	 * accounts: invoiced − credited is what 4100, 4190 and 2100 moved, collected −
	 * collectionsReversed is what 1100 and 1150 moved.
	 */
	@Transactional(readOnly = true)
	public MonthlySales monthlySales(YearMonth requestedFrom, YearMonth requestedTo) {
		UUID tenantId = TenantContext.required().tenantId();
		YearMonth to = requestedTo == null ? YearMonth.from(Ledger.today()) : requestedTo;
		YearMonth from = requestedFrom == null ? to.minusMonths(11) : requestedFrom;
		if (from.isAfter(to) || from.plusMonths(36).isBefore(to.plusMonths(1))) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RANGE", "The range must be 1 to 36 months, from before to");
		}
		LocalDate first = from.atDay(1);
		LocalDate end = to.plusMonths(1).atDay(1);
		// Timestamps are compared as timestamps (so the indexes on created_at can be used) and
		// only the rows inside the range are put into their Seoul month.
		List<SalesMonth> months = jdbc.query("""
				WITH range AS (SELECT ?::date AS first, ?::date AS last,
				                      (?::date::timestamp AT TIME ZONE '%1$s') AS first_at, (?::date::timestamp AT TIME ZONE '%1$s') AS last_at),
				months AS (SELECT generate_series(first, last - 1, interval '1 month')::date AS month FROM range),
				ordered AS (
				    SELECT date_trunc('month', o.created_at AT TIME ZONE '%1$s')::date AS month, count(*) AS orders, sum(o.total) AS amount
				    FROM sales_orders o, range r
				    WHERE o.tenant_id = ? AND o.created_at >= r.first_at AND o.created_at < r.last_at AND o.status <> 'CANCELLED' GROUP BY 1),
				shipped AS (
				    SELECT date_trunc('month', s.created_at AT TIME ZONE '%1$s')::date AS month, sum(sl.quantity) AS quantity,
				           sum(sl.quantity * ol.unit_price) AS amount
				    FROM shipments s CROSS JOIN range r
				    JOIN shipment_lines sl ON sl.tenant_id = s.tenant_id AND sl.shipment_id = s.id
				    JOIN sales_order_lines ol ON ol.tenant_id = sl.tenant_id AND ol.id = sl.order_line_id
				    WHERE s.tenant_id = ? AND s.created_at >= r.first_at AND s.created_at < r.last_at GROUP BY 1),
				returned AS (
				    SELECT date_trunc('month', t.created_at AT TIME ZONE '%1$s')::date AS month, sum(tl.quantity * ol.unit_price) AS amount
				    FROM sales_returns t CROSS JOIN range r
				    JOIN sales_return_lines tl ON tl.tenant_id = t.tenant_id AND tl.return_id = t.id
				    JOIN shipment_lines sl ON sl.tenant_id = tl.tenant_id AND sl.id = tl.shipment_line_id
				    JOIN sales_order_lines ol ON ol.tenant_id = sl.tenant_id AND ol.id = sl.order_line_id
				    WHERE t.tenant_id = ? AND t.created_at >= r.first_at AND t.created_at < r.last_at GROUP BY 1),
				invoiced AS (
				    SELECT date_trunc('month', i.invoice_date)::date AS month, count(*) AS invoices, sum(i.total) AS amount
				    FROM invoices i, range r WHERE i.tenant_id = ? AND i.invoice_date >= r.first AND i.invoice_date < r.last GROUP BY 1),
				credited AS (
				    SELECT date_trunc('month', n.credit_date)::date AS month, sum(n.total) AS amount
				    FROM credit_notes n, range r WHERE n.tenant_id = ? AND n.credit_date >= r.first AND n.credit_date < r.last GROUP BY 1),
				collected AS (
				    SELECT date_trunc('month', c.receipt_date)::date AS month, sum(c.amount) AS amount
				    FROM receipts c, range r WHERE c.tenant_id = ? AND c.receipt_date >= r.first AND c.receipt_date < r.last GROUP BY 1),
				reversed AS (
				    SELECT date_trunc('month', c.reversed_at AT TIME ZONE '%1$s')::date AS month, sum(c.amount) AS amount
				    FROM receipts c, range r
				    WHERE c.tenant_id = ? AND c.reversed_at >= r.first_at AND c.reversed_at < r.last_at GROUP BY 1)
				SELECT to_char(m.month, 'YYYY-MM') AS month, coalesce(o.orders, 0) AS orders, coalesce(o.amount, 0) AS ordered,
				       coalesce(s.quantity, 0) AS shipped_quantity, coalesce(s.amount, 0) AS shipped, coalesce(t.amount, 0) AS returned,
				       coalesce(i.invoices, 0) AS invoices, coalesce(i.amount, 0) AS invoiced, coalesce(n.amount, 0) AS credited,
				       coalesce(c.amount, 0) AS collected, coalesce(v.amount, 0) AS reversed
				FROM months m LEFT JOIN ordered o USING (month) LEFT JOIN shipped s USING (month) LEFT JOIN returned t USING (month)
				LEFT JOIN invoiced i USING (month) LEFT JOIN credited n USING (month) LEFT JOIN collected c USING (month)
				LEFT JOIN reversed v USING (month)
				ORDER BY m.month""".formatted(ZONE),
				(rs, i) -> new SalesMonth(rs.getString("month"), rs.getInt("orders"), rs.getLong("ordered"), rs.getLong("shipped_quantity"),
						rs.getLong("shipped"), rs.getLong("returned"), rs.getInt("invoices"), rs.getLong("invoiced"), rs.getLong("credited"),
						rs.getLong("collected"), rs.getLong("reversed")),
				first, end, first, end, tenantId, tenantId, tenantId, tenantId, tenantId, tenantId, tenantId);
		return new MonthlySales(from.toString(), to.toString(), months);
	}
}