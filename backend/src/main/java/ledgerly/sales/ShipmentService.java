package ledgerly.sales;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import ledgerly.audit.AuditLog;
import ledgerly.billing.CreditNotes;
import ledgerly.inventory.InventoryService;
import ledgerly.platform.ApiException;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.Idempotency;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.TenantContext;
import ledgerly.sales.SalesOrderService.Order;
import ledgerly.sales.SalesOrderService.OrderLine;
import ledgerly.sales.SalesOrderService.OrderStatus;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Shipments and returns: the two documents that move goods for an order.
 *
 * <p>Both are posted once and never changed. A shipment that should not have happened is corrected
 * by a return, which is a document of its own. Posting is idempotent in the same way as a stock
 * receipt: the caller's key is locked, a document already posted under it is returned as it is,
 * and the same key with different content is refused.
 *
 * <p>One transaction covers the document, the order lines, the order status, the stock balance and
 * the stock ledger. The order row is locked first, so twenty shipments of one order are posted one
 * after another and the last ones find nothing left to ship.
 */
@Service
public class ShipmentService {
	public record LineQuantity(UUID lineId, long quantity) {}

	public record ShipmentLine(UUID id, UUID orderLineId, String sku, String itemName, String unit, long quantity,
			long returnedQty) {}

	public record Shipment(UUID id, String shipmentNo, UUID orderId, UUID createdBy, Instant createdAt, List<ShipmentLine> lines) {}

	public record ReturnLine(UUID shipmentLineId, String sku, String itemName, long quantity) {}

	public record SalesReturn(UUID id, String returnNo, UUID orderId, UUID shipmentId, String shipmentNo, String reason,
			UUID createdBy, Instant createdAt, List<ReturnLine> lines) {}

	/** {@code replayed} is true when the key had been used before and nothing was posted this time. */
	public record Posted<T>(T document, boolean replayed) {}

	private final JdbcTemplate jdbc;
	private final OrderStore orders;
	private final InventoryService inventory;
	private final DocumentNumbers numbers;
	private final Idempotency idempotency;
	private final AuditLog auditLog;
	private final CreditNotes creditNotes;

	ShipmentService(JdbcTemplate jdbc, OrderStore orders, InventoryService inventory, DocumentNumbers numbers,
			Idempotency idempotency, AuditLog auditLog, CreditNotes creditNotes) {
		this.jdbc = jdbc;
		this.orders = orders;
		this.inventory = inventory;
		this.numbers = numbers;
		this.idempotency = idempotency;
		this.auditLog = auditLog;
		this.creditNotes = creditNotes;
	}

	// --- Shipment -----------------------------------------------------------------------------

	/**
	 * Ships the given quantities of the given order lines. A line can ship at most what it has
	 * reserved; reserved becomes shipped on the line, and on hand and reserved both go down in the
	 * warehouse. The order becomes SHIPPED when every line is complete, otherwise PARTIALLY_SHIPPED.
	 */
	@Transactional
	public Posted<Shipment> ship(UUID orderId, List<LineQuantity> requested, UUID key) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		String hash = hash("SHIPMENT", orderId, requested);
		idempotency.lock("shipment", key);
		Optional<Map<String, Object>> earlier = jdbc.queryForList(
				"SELECT id, request_hash FROM shipments WHERE tenant_id = ? AND idempotency_key = ?", tenantId, key)
				.stream().findFirst();
		if (earlier.isPresent()) {
			if (!hash.equals(earlier.get().get("request_hash"))) {
				throw Idempotency.conflict();
			}
			return new Posted<>(shipment(tenantId, (UUID) earlier.get().get("id")), true);
		}

		Order order = orders.lock(tenantId, orderId);
		SalesOrderService.require(order, OrderStatus.CONFIRMED, OrderStatus.PARTIALLY_SHIPPED);
		Map<UUID, OrderLine> lines = order.lines().stream().collect(Collectors.toMap(OrderLine::id, Function.identity()));
		Map<UUID, Long> quantities = distinct(requested);
		for (Map.Entry<UUID, Long> entry : quantities.entrySet()) {
			OrderLine line = lines.get(entry.getKey());
			if (line == null) {
				throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_LINE_NOT_FOUND", "No such line on this order");
			}
			if (entry.getValue() > line.reservedQty()) {
				throw new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_RESERVATION",
						line.sku() + ": " + line.reservedQty() + " reserved, " + entry.getValue() + " requested");
			}
		}

		String shipmentNo = numbers.next("SH");
		UUID shipmentId = jdbc.queryForObject("""
				INSERT INTO shipments (tenant_id, shipment_no, order_id, idempotency_key, request_hash, created_by, request_id)
				VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id""",
				UUID.class, tenantId, shipmentNo, orderId, key, hash, scope.userId(), RequestIdFilter.current());
		List<Map<String, Object>> shipped = new ArrayList<>();
		boolean complete = true;
		for (OrderLine line : SalesOrderService.byItem(order.lines())) {
			long quantity = quantities.getOrDefault(line.id(), 0L);
			complete &= line.shippedQty() + quantity == line.quantity();
			if (quantity == 0) {
				continue;
			}
			orders.ship(tenantId, line.id(), quantity);
			inventory.ship(line.itemId(), order.warehouseId(), quantity, "SHIPMENT", shipmentNo, Idempotency.derive(key, line.id()));
			jdbc.update("""
					INSERT INTO shipment_lines (tenant_id, shipment_id, order_id, order_line_id, quantity)
					VALUES (?, ?, ?, ?, ?)""", tenantId, shipmentId, orderId, line.id(), quantity);
			shipped.add(Map.of("sku", line.sku(), "quantity", quantity));
		}
		OrderStatus next = complete ? OrderStatus.SHIPPED : OrderStatus.PARTIALLY_SHIPPED;
		orders.transition(tenantId, order, next, "");

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", next.name());
		after.put("documentNo", shipmentNo);
		after.put("lines", shipped);
		auditLog.record("ORDER_SHIPPED", SalesOrderService.TARGET, orderId.toString(), Map.of("status", order.status().name()), after);
		return new Posted<>(shipment(tenantId, shipmentId), false);
	}

	@Transactional(readOnly = true)
	public List<Shipment> shipments(UUID orderId) {
		UUID tenantId = TenantContext.required().tenantId();
		orders.find(tenantId, orderId).orElseThrow(OrderStore::notFound);
		return loadShipments(tenantId, "s.order_id = ?", orderId);
	}

	// --- Return -------------------------------------------------------------------------------

	/**
	 * Takes goods back against the lines of one posted shipment. A shipment line can come back at
	 * most once in total; the shipment itself is not touched. The goods return to the warehouse the
	 * order shipped from. The order's status and amounts do not change. If the goods had been
	 * invoiced, the return also posts a credit note against those invoices.
	 */
	@Transactional
	public Posted<SalesReturn> returnGoods(UUID shipmentId, String reason, List<LineQuantity> requested, UUID key) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		String hash = hash("RETURN:" + reason, shipmentId, requested);
		idempotency.lock("return", key);
		Optional<Map<String, Object>> earlier = jdbc.queryForList(
				"SELECT id, request_hash FROM sales_returns WHERE tenant_id = ? AND idempotency_key = ?", tenantId, key)
				.stream().findFirst();
		if (earlier.isPresent()) {
			if (!hash.equals(earlier.get().get("request_hash"))) {
				throw Idempotency.conflict();
			}
			return new Posted<>(loadReturns(tenantId, "r.id = ?", earlier.get().get("id")).get(0), true);
		}

		UUID orderId = jdbc.queryForList("SELECT order_id FROM shipments WHERE tenant_id = ? AND id = ?", UUID.class,
				tenantId, shipmentId).stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SHIPMENT_NOT_FOUND", "No such shipment in this tenant"));
		// The order lock also makes "returned so far" below a stable figure.
		Order order = orders.lock(tenantId, orderId);
		Map<UUID, OrderLine> orderLines = order.lines().stream().collect(Collectors.toMap(OrderLine::id, Function.identity()));
		Map<UUID, ShipmentLine> shipmentLines = shipment(tenantId, shipmentId).lines().stream()
				.collect(Collectors.toMap(ShipmentLine::id, Function.identity()));
		Map<UUID, Long> quantities = distinct(requested);
		for (Map.Entry<UUID, Long> entry : quantities.entrySet()) {
			ShipmentLine line = shipmentLines.get(entry.getKey());
			if (line == null) {
				throw new ApiException(HttpStatus.NOT_FOUND, "SHIPMENT_LINE_NOT_FOUND", "No such line on this shipment");
			}
			if (entry.getValue() > line.quantity() - line.returnedQty()) {
				throw new ApiException(HttpStatus.CONFLICT, "RETURN_EXCEEDS_SHIPPED", line.sku() + ": "
						+ (line.quantity() - line.returnedQty()) + " can still be returned, " + entry.getValue() + " requested");
			}
		}

		String returnNo = numbers.next("RT");
		UUID returnId = jdbc.queryForObject("""
				INSERT INTO sales_returns (tenant_id, return_no, order_id, shipment_id, reason, idempotency_key, request_hash,
				    created_by, request_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
				UUID.class, tenantId, returnNo, orderId, shipmentId, reason, key, hash, scope.userId(), RequestIdFilter.current());
		List<ShipmentLine> ordered = new ArrayList<>(shipmentLines.values());
		ordered.sort(Comparator.comparing(line -> orderLines.get(line.orderLineId()).itemId()));
		List<Map<String, Object>> returned = new ArrayList<>();
		Map<UUID, Long> returnedByOrderLine = new LinkedHashMap<>();
		for (ShipmentLine line : ordered) {
			long quantity = quantities.getOrDefault(line.id(), 0L);
			if (quantity == 0) {
				continue;
			}
			OrderLine orderLine = orderLines.get(line.orderLineId());
			inventory.receiveReturn(orderLine.itemId(), order.warehouseId(), quantity, reason, "SALES_RETURN", returnNo,
					Idempotency.derive(key, line.id()));
			jdbc.update("""
					INSERT INTO sales_return_lines (tenant_id, return_id, shipment_id, shipment_line_id, quantity)
					VALUES (?, ?, ?, ?, ?)""", tenantId, returnId, shipmentId, line.id(), quantity);
			returned.add(Map.of("sku", line.sku(), "quantity", quantity));
			returnedByOrderLine.merge(orderLine.id(), quantity, Long::sum);
		}
		// Goods that had already been invoiced are credited in the same transaction as their return.
		Map<UUID, Long> credited = creditNotes.forReturn(orderId, returnId, returnNo, reason, returnedByOrderLine);
		returnedByOrderLine.forEach((lineId, quantity) -> orders.addReturned(tenantId, lineId, quantity, credited.getOrDefault(lineId, 0L)));
		orders.touch(tenantId, order);

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", order.status().name());
		after.put("documentNo", returnNo);
		after.put("reason", reason);
		after.put("lines", returned);
		auditLog.record("ORDER_RETURNED", SalesOrderService.TARGET, orderId.toString(), Map.of("status", order.status().name()), after);
		return new Posted<>(loadReturns(tenantId, "r.id = ?", returnId).get(0), false);
	}

	@Transactional(readOnly = true)
	public List<SalesReturn> returns(UUID orderId) {
		UUID tenantId = TenantContext.required().tenantId();
		orders.find(tenantId, orderId).orElseThrow(OrderStore::notFound);
		return loadReturns(tenantId, "r.order_id = ?", orderId);
	}

	// --- Loading ------------------------------------------------------------------------------

	private Shipment shipment(UUID tenantId, UUID shipmentId) {
		return loadShipments(tenantId, "s.id = ?", shipmentId).stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SHIPMENT_NOT_FOUND", "No such shipment in this tenant"));
	}

	private List<Shipment> loadShipments(UUID tenantId, String condition, Object value) {
		Map<UUID, List<ShipmentLine>> lines = new HashMap<>();
		jdbc.query("""
				SELECT sl.id, sl.shipment_id, sl.order_line_id, ol.sku, ol.item_name, ol.unit, sl.quantity,
				       coalesce((SELECT sum(rl.quantity) FROM sales_return_lines rl
				                 WHERE rl.tenant_id = sl.tenant_id AND rl.shipment_line_id = sl.id), 0)::bigint AS returned_qty
				FROM shipment_lines sl
				JOIN shipments s ON s.tenant_id = sl.tenant_id AND s.id = sl.shipment_id
				JOIN sales_order_lines ol ON ol.tenant_id = sl.tenant_id AND ol.id = sl.order_line_id
				WHERE sl.tenant_id = ? AND\s""" + condition + " ORDER BY ol.line_no",
				rs -> {
					lines.computeIfAbsent(rs.getObject("shipment_id", UUID.class), id -> new ArrayList<>())
							.add(new ShipmentLine(rs.getObject("id", UUID.class), rs.getObject("order_line_id", UUID.class),
									rs.getString("sku"), rs.getString("item_name"), rs.getString("unit"), rs.getLong("quantity"),
									rs.getLong("returned_qty")));
				}, tenantId, value);
		return jdbc.query("SELECT s.id, s.shipment_no, s.order_id, s.created_by, s.created_at FROM shipments s"
				+ " WHERE s.tenant_id = ? AND " + condition + " ORDER BY s.created_at, s.shipment_no",
				(rs, i) -> new Shipment(rs.getObject("id", UUID.class), rs.getString("shipment_no"),
						rs.getObject("order_id", UUID.class), rs.getObject("created_by", UUID.class),
						rs.getTimestamp("created_at").toInstant(), lines.getOrDefault(rs.getObject("id", UUID.class), List.of())),
				tenantId, value);
	}

	private List<SalesReturn> loadReturns(UUID tenantId, String condition, Object value) {
		Map<UUID, List<ReturnLine>> lines = new HashMap<>();
		jdbc.query("""
				SELECT rl.return_id, rl.shipment_line_id, ol.sku, ol.item_name, rl.quantity
				FROM sales_return_lines rl
				JOIN sales_returns r ON r.tenant_id = rl.tenant_id AND r.id = rl.return_id
				JOIN shipment_lines sl ON sl.tenant_id = rl.tenant_id AND sl.id = rl.shipment_line_id
				JOIN sales_order_lines ol ON ol.tenant_id = sl.tenant_id AND ol.id = sl.order_line_id
				WHERE rl.tenant_id = ? AND\s""" + condition + " ORDER BY ol.line_no",
				rs -> {
					lines.computeIfAbsent(rs.getObject("return_id", UUID.class), id -> new ArrayList<>())
							.add(new ReturnLine(rs.getObject("shipment_line_id", UUID.class), rs.getString("sku"),
									rs.getString("item_name"), rs.getLong("quantity")));
				}, tenantId, value);
		return jdbc.query("""
				SELECT r.id, r.return_no, r.order_id, r.shipment_id, s.shipment_no, r.reason, r.created_by, r.created_at
				FROM sales_returns r JOIN shipments s ON s.tenant_id = r.tenant_id AND s.id = r.shipment_id
				WHERE r.tenant_id = ? AND\s""" + condition + " ORDER BY r.created_at, r.return_no",
				(rs, i) -> new SalesReturn(rs.getObject("id", UUID.class), rs.getString("return_no"),
						rs.getObject("order_id", UUID.class), rs.getObject("shipment_id", UUID.class), rs.getString("shipment_no"),
						rs.getString("reason"), rs.getObject("created_by", UUID.class), rs.getTimestamp("created_at").toInstant(),
						lines.getOrDefault(rs.getObject("id", UUID.class), List.of())),
				tenantId, value);
	}

	// --- Helpers ------------------------------------------------------------------------------

	/** Line id to quantity; a line named twice or a quantity that is not positive is a malformed request. */
	private static Map<UUID, Long> distinct(List<LineQuantity> requested) {
		Map<UUID, Long> quantities = new LinkedHashMap<>();
		if (requested != null) {
			for (LineQuantity line : requested) {
				if (line.quantity() <= 0 || line.quantity() > SalesOrderService.MAX_LINE_QUANTITY
						|| quantities.put(line.lineId(), line.quantity()) != null) {
					quantities.clear();
					break;
				}
			}
		}
		if (quantities.isEmpty()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Name each line once, with a positive quantity");
		}
		return quantities;
	}

	private static String hash(String kind, UUID parent, List<LineQuantity> requested) {
		List<String> parts = new ArrayList<>(List.of(kind, parent.toString()));
		if (requested != null) {
			requested.stream().map(line -> line.lineId() + "=" + line.quantity()).sorted().forEach(parts::add);
		}
		return Idempotency.hash(parts);
	}
}
