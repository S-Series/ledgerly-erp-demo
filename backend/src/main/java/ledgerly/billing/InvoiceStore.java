package ledgerly.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ledgerly.platform.ApiException;
import ledgerly.platform.Sql;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Locks invoices and changes the two figures of an invoice that may change after posting: how
 * much has been paid and how much has been credited.
 *
 * <p>Everything that moves money onto or off an invoice locks its row first, so those operations
 * run one after another per invoice and each sees the open amount the previous one left. When an
 * operation needs several rows it takes them in one order everywhere: the order, then invoices by
 * id, then receipts by id. That fixed order is what keeps concurrent operations from deadlocking.
 */
@Repository
class InvoiceStore {
	/** An invoice as read under its row lock. */
	record Locked(UUID id, String invoiceNo, UUID orderId, UUID customerId, long subtotal, long tax, long total, long paid,
			long credited) {
		long open() {
			return total - paid - credited;
		}
	}

	private static final String COLUMNS =
			"id, invoice_no, order_id, customer_id, subtotal, tax, total, paid_amount, credited_amount";
	private static final RowMapper<Locked> MAPPER = (rs, i) -> new Locked(rs.getObject("id", UUID.class),
			rs.getString("invoice_no"), rs.getObject("order_id", UUID.class), rs.getObject("customer_id", UUID.class),
			rs.getLong("subtotal"), rs.getLong("tax"), rs.getLong("total"), rs.getLong("paid_amount"), rs.getLong("credited_amount"));

	private final JdbcTemplate jdbc;

	InvoiceStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	static ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND", "No such invoice in this tenant");
	}

	Optional<UUID> orderOf(UUID tenantId, UUID invoiceId) {
		return jdbc.queryForList("SELECT order_id FROM invoices WHERE tenant_id = ? AND id = ?", UUID.class, tenantId, invoiceId)
				.stream().findFirst();
	}

	Locked lock(UUID tenantId, UUID invoiceId) {
		return jdbc.query("SELECT " + COLUMNS + " FROM invoices WHERE tenant_id = ? AND id = ? FOR UPDATE", MAPPER, tenantId, invoiceId)
				.stream().findFirst().orElseThrow(InvoiceStore::notFound);
	}

	/** Locks the given invoices in id order and returns them in that order. */
	List<Locked> lockAll(UUID tenantId, Collection<UUID> invoiceIds) {
		if (invoiceIds.isEmpty()) {
			return List.of();
		}
		List<Object> args = new ArrayList<>();
		args.add(tenantId);
		args.addAll(invoiceIds);
		return jdbc.query("SELECT " + COLUMNS + " FROM invoices WHERE tenant_id = ? AND id IN ("
				+ Sql.placeholders(invoiceIds.size()) + ") ORDER BY id FOR UPDATE", MAPPER, args.toArray());
	}

	/** Locks the invoices with the given numbers, in id order. Numbers that do not exist in this tenant are simply absent. */
	List<Locked> lockByNumber(UUID tenantId, Collection<String> invoiceNos) {
		if (invoiceNos.isEmpty()) {
			return List.of();
		}
		List<Object> args = new ArrayList<>();
		args.add(tenantId);
		args.addAll(invoiceNos);
		return jdbc.query("SELECT " + COLUMNS + " FROM invoices WHERE tenant_id = ? AND invoice_no IN ("
				+ Sql.placeholders(invoiceNos.size()) + ") ORDER BY id FOR UPDATE", MAPPER, args.toArray());
	}

	/**
	 * Adds to the paid and the credited amount and sets the status that follows from them. The
	 * caller holds the row lock. The table's CHECK constraints refuse a result in which paid plus
	 * credited would exceed the total, or a status that does not match the figures.
	 */
	void adjust(UUID tenantId, UUID invoiceId, long paidDelta, long creditedDelta) {
		int updated = jdbc.update("""
				UPDATE invoices i SET paid_amount = n.paid, credited_amount = n.credited,
				    status = CASE WHEN n.credited = i.total THEN 'VOID'
				                  WHEN n.paid + n.credited = i.total THEN 'PAID'
				                  WHEN n.paid + n.credited > 0 THEN 'PARTIALLY_PAID'
				                  ELSE 'OPEN' END
				FROM (SELECT id, paid_amount + ? AS paid, credited_amount + ? AS credited FROM invoices
				      WHERE tenant_id = ? AND id = ?) n
				WHERE i.tenant_id = ? AND i.id = n.id""", paidDelta, creditedDelta, tenantId, invoiceId, tenantId);
		if (updated != 1) {
			throw notFound();
		}
	}

	/**
	 * The share of {@code amount} that belongs to {@code part} out of {@code whole}, rounded half
	 * up. Used cumulatively (see the tax rule in {@link InvoiceService}), so that the pieces add up
	 * to the whole amount exactly.
	 */
	static long share(long amount, long part, long whole) {
		if (whole == 0) {
			return 0;
		}
		return BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(part))
				.divide(BigDecimal.valueOf(whole), 0, RoundingMode.HALF_UP).longValueExact();
	}
}
