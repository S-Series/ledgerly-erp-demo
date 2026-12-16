package ledgerly.sales;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ledgerly.platform.ApiException;
import ledgerly.sales.SalesOrderService.Order;
import ledgerly.sales.SalesOrderService.OrderLine;
import ledgerly.sales.SalesOrderService.OrderStatus;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and locks orders, and performs their status changes.
 *
 * <p>Every operation that changes an order first locks its row ({@link #lock}), so operations on
 * one order run one after another and each sees what the previous one committed. The status
 * change itself is still a conditional UPDATE ({@link #transition}) that names the status and
 * version it expects and must hit exactly one row.
 */
@Repository
class OrderStore {
	private static final String ORDER_SQL = """
			SELECT o.id, o.order_no, o.status, o.customer_id, c.code AS customer_code, c.name AS customer_name,
			       o.warehouse_id, w.code AS warehouse_code, o.currency, o.tax_rate_bps, o.subtotal, o.tax, o.total, o.note,
			       o.approval_reasons, o.created_by, o.submitted_by, o.submitted_at, o.approved_by, o.approved_at,
			       o.rejection_reason, o.close_reason, o.closed_at, o.version, o.created_at, o.updated_at
			FROM sales_orders o
			JOIN customers c ON c.tenant_id = o.tenant_id AND c.id = o.customer_id
			JOIN warehouses w ON w.tenant_id = o.tenant_id AND w.id = o.warehouse_id
			WHERE o.tenant_id = ? AND o.id = ?""";

	private final JdbcTemplate jdbc;

	OrderStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	Optional<Order> find(UUID tenantId, UUID orderId) {
		return load(tenantId, orderId, ORDER_SQL);
	}

	/** Loads the order and holds its row lock until the transaction ends. */
	Order lock(UUID tenantId, UUID orderId) {
		return load(tenantId, orderId, ORDER_SQL + " FOR UPDATE OF o").orElseThrow(OrderStore::notFound);
	}

	static ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "No such order in this tenant");
	}

	private Optional<Order> load(UUID tenantId, UUID orderId, String sql) {
		Optional<Order> header = jdbc.query(sql, (rs, i) -> header(rs), tenantId, orderId).stream().findFirst();
		if (header.isEmpty()) {
			return header;
		}
		// What is neither reserved nor shipped is backordered, but only while the order can still ship.
		OrderStatus status = header.get().status();
		boolean open = status == OrderStatus.CONFIRMED || status == OrderStatus.PARTIALLY_SHIPPED;
		List<OrderLine> lines = jdbc.query("""
				SELECT id, line_no, item_id, sku, item_name, unit, unit_price, quantity, line_total,
				       reserved_qty, shipped_qty, returned_qty
				FROM sales_order_lines WHERE tenant_id = ? AND order_id = ? ORDER BY line_no""",
				(rs, i) -> {
					long quantity = rs.getLong("quantity");
					long reserved = rs.getLong("reserved_qty");
					long shipped = rs.getLong("shipped_qty");
					return new OrderLine(rs.getObject("id", UUID.class), rs.getInt("line_no"), rs.getObject("item_id", UUID.class),
							rs.getString("sku"), rs.getString("item_name"), rs.getString("unit"), rs.getLong("unit_price"),
							quantity, rs.getLong("line_total"), reserved, shipped, rs.getLong("returned_qty"),
							open ? quantity - reserved - shipped : 0);
				}, tenantId, orderId);
		return Optional.of(header.get().withLines(lines));
	}

	private static Order header(ResultSet rs) throws SQLException {
		String reasons = rs.getString("approval_reasons");
		return new Order(rs.getObject("id", UUID.class), rs.getString("order_no"), OrderStatus.valueOf(rs.getString("status")),
				rs.getObject("customer_id", UUID.class), rs.getString("customer_code"), rs.getString("customer_name"),
				rs.getObject("warehouse_id", UUID.class), rs.getString("warehouse_code"), rs.getString("currency"),
				rs.getInt("tax_rate_bps"), rs.getLong("subtotal"), rs.getLong("tax"), rs.getLong("total"), rs.getString("note"),
				reasons == null || reasons.isEmpty() ? List.of() : Arrays.asList(reasons.split(",")),
				rs.getObject("created_by", UUID.class), rs.getObject("submitted_by", UUID.class), instant(rs, "submitted_at"),
				rs.getObject("approved_by", UUID.class), instant(rs, "approved_at"), rs.getString("rejection_reason"),
				rs.getString("close_reason"), instant(rs, "closed_at"), rs.getInt("version"), instant(rs, "created_at"),
				instant(rs, "updated_at"), List.of());
	}

	static Instant instant(ResultSet rs, String column) throws SQLException {
		Timestamp value = rs.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	/**
	 * Moves the order from the status and version the caller read to {@code next}, with any extra
	 * columns in {@code assignments} (for example {@code "approved_by = ?, approved_at = now()"}).
	 * Anything but exactly one changed row means the order is not what the caller thinks it is.
	 */
	void transition(UUID tenantId, Order order, OrderStatus next, String assignments, Object... values) {
		List<Object> args = new ArrayList<>();
		args.add(next.name());
		args.addAll(Arrays.asList(values));
		args.addAll(List.of(tenantId, order.id(), order.status().name(), order.version()));
		int updated = jdbc.update("UPDATE sales_orders SET status = ?, " + (assignments.isEmpty() ? "" : assignments + ", ")
				+ "version = version + 1, updated_at = now() WHERE tenant_id = ? AND id = ? AND status = ? AND version = ?",
				args.toArray());
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", "The order was changed by someone else; reload and retry");
		}
	}

	/** Marks the order as changed without a status change, so screens holding the old version notice. */
	void touch(UUID tenantId, Order order) {
		transition(tenantId, order, order.status(), "");
	}

	void addReserved(UUID tenantId, UUID lineId, long quantity) {
		exactlyOne(jdbc.update("UPDATE sales_order_lines SET reserved_qty = reserved_qty + ? WHERE tenant_id = ? AND id = ?",
				quantity, tenantId, lineId));
	}

	void clearReserved(UUID tenantId, UUID lineId, long expected) {
		exactlyOne(jdbc.update("""
				UPDATE sales_order_lines SET reserved_qty = 0 WHERE tenant_id = ? AND id = ? AND reserved_qty = ?""",
				tenantId, lineId, expected));
	}

	/** Reserved becomes shipped; refuses to ship more than the line has reserved. */
	void ship(UUID tenantId, UUID lineId, long quantity) {
		exactlyOne(jdbc.update("""
				UPDATE sales_order_lines SET reserved_qty = reserved_qty - ?, shipped_qty = shipped_qty + ?
				WHERE tenant_id = ? AND id = ? AND reserved_qty >= ?""", quantity, quantity, tenantId, lineId, quantity));
	}

	/**
	 * Refuses to count more returned than was shipped. {@code credited} is the part of the return
	 * that had been invoiced and was credited; both figures change in one statement because the
	 * line's constraints tie them together (invoiced + returned - credited can never exceed shipped).
	 */
	void addReturned(UUID tenantId, UUID lineId, long quantity, long credited) {
		exactlyOne(jdbc.update("""
				UPDATE sales_order_lines SET returned_qty = returned_qty + ?, credited_qty = credited_qty + ?
				WHERE tenant_id = ? AND id = ? AND returned_qty + ? <= shipped_qty""", quantity, credited, tenantId, lineId, quantity));
	}

	private static void exactlyOne(int updated) {
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_STATE", "The order line changed; reload and retry");
		}
	}
}
