package ledgerly.sales;

import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.inventory.InventoryService;
import ledgerly.platform.ApiException;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.Page;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The life of a sales order up to the point where goods leave: draft, submission, approval,
 * allocation of stock, cancellation and close. Shipments and returns are in {@link ShipmentService}.
 *
 * <pre>
 * DRAFT -> PENDING_APPROVAL -> CONFIRMED -> PARTIALLY_SHIPPED -> SHIPPED
 *   |  \________________________^   |             |
 *   |        (no approval needed)   |             +-> CLOSED (rest of the reservation released)
 *   +----------+--------------------+-> CANCELLED (only while nothing has shipped)
 *   PENDING_APPROVAL -> DRAFT (rejected)
 * </pre>
 *
 * <p>Every method that changes an order locks the order row first, checks the status it requires
 * and then changes it with a conditional UPDATE. Nothing here deletes an order.
 */
@Service
public class SalesOrderService {
	public static final String TARGET = "SALES_ORDER";
	public static final int MAX_LINES = 100;
	public static final long MAX_LINE_QUANTITY = 1_000_000_000L;
	/** Upper bound for an order total in minor units; far above any real order, far below bigint overflow. */
	public static final long MAX_TOTAL = 1_000_000_000_000_000L;

	public enum OrderStatus { DRAFT, PENDING_APPROVAL, CONFIRMED, PARTIALLY_SHIPPED, SHIPPED, CLOSED, CANCELLED }

	/**
	 * {@code backorderedQty} is what is neither reserved nor shipped while the order can still
	 * ship; it is zero in every other status.
	 */
	public record OrderLine(UUID id, int lineNo, UUID itemId, String sku, String itemName, String unit, long unitPrice,
			long quantity, long lineTotal, long reservedQty, long shippedQty, long returnedQty, long backorderedQty) {}

	/** Amounts are in minor currency units. {@code approvalReasons} is empty unless approval was required. */
	public record Order(UUID id, String orderNo, OrderStatus status, UUID customerId, String customerCode, String customerName,
			UUID warehouseId, String warehouseCode, String currency, int taxRateBps, long subtotal, long tax, long total,
			String note, List<String> approvalReasons, UUID createdBy, UUID submittedBy, Instant submittedAt, UUID approvedBy,
			Instant approvedAt, String rejectionReason, String closeReason, Instant closedAt, int version, Instant createdAt,
			Instant updatedAt, List<OrderLine> lines) {
		Order withLines(List<OrderLine> lines) {
			return new Order(id, orderNo, status, customerId, customerCode, customerName, warehouseId, warehouseCode, currency,
					taxRateBps, subtotal, tax, total, note, approvalReasons, createdBy, submittedBy, submittedAt, approvedBy,
					approvedAt, rejectionReason, closeReason, closedAt, version, createdAt, updatedAt, lines);
		}
	}

	public record OrderSummary(UUID id, String orderNo, OrderStatus status, String customerCode, String customerName,
			String warehouseCode, long total, String currency, Instant createdAt) {}

	public record LineRequest(UUID itemId, long quantity) {}

	public record Draft(UUID customerId, UUID warehouseId, String note, List<LineRequest> lines) {}

	private record PricedLine(UUID itemId, String sku, String name, String unit, long unitPrice, long quantity, long lineTotal) {}

	private record Priced(String customerCode, String warehouseCode, String currency, int taxRateBps, long subtotal, long tax,
			long total, List<PricedLine> lines) {}

	/** Orders that may still ship: their whole unbilled remainder counts against the customer's credit limit. */
	private static final String OPEN_STATUSES = "'PENDING_APPROVAL', 'CONFIRMED', 'PARTIALLY_SHIPPED', 'SHIPPED'";

	private final JdbcTemplate jdbc;
	private final OrderStore orders;
	private final InventoryService inventory;
	private final DocumentNumbers numbers;
	private final AuditLog auditLog;

	SalesOrderService(JdbcTemplate jdbc, OrderStore orders, InventoryService inventory, DocumentNumbers numbers,
			AuditLog auditLog) {
		this.jdbc = jdbc;
		this.orders = orders;
		this.inventory = inventory;
		this.numbers = numbers;
		this.auditLog = auditLog;
	}

	// --- Reading ------------------------------------------------------------------------------

	/** Newest first; the cursor is the creation time and id of the last order of the previous page. */
	@Transactional(readOnly = true)
	public Page<OrderSummary> list(OrderStatus status, String after, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String afterTime = null;
		String afterId = null;
		if (after != null && !after.isBlank()) {
			int comma = after.indexOf(',');
			try {
				afterTime = Instant.parse(after.substring(0, Math.max(comma, 0))).toString();
				afterId = UUID.fromString(after.substring(comma + 1)).toString();
			} catch (DateTimeParseException | IllegalArgumentException e) {
				throw invalid("Malformed cursor");
			}
		}
		String statusName = status == null ? null : status.name();
		List<OrderSummary> rows = jdbc.query("""
				SELECT o.id, o.order_no, o.status, c.code AS customer_code, c.name AS customer_name, w.code AS warehouse_code,
				       o.total, o.currency, o.created_at
				FROM sales_orders o
				JOIN customers c ON c.tenant_id = o.tenant_id AND c.id = o.customer_id
				JOIN warehouses w ON w.tenant_id = o.tenant_id AND w.id = o.warehouse_id
				WHERE o.tenant_id = ?
				  AND (?::text IS NULL OR o.status = ?)
				  AND (?::timestamptz IS NULL OR (o.created_at, o.id) < (?::timestamptz, ?::uuid))
				ORDER BY o.created_at DESC, o.id DESC LIMIT ?""",
				(rs, i) -> new OrderSummary(rs.getObject("id", UUID.class), rs.getString("order_no"),
						OrderStatus.valueOf(rs.getString("status")), rs.getString("customer_code"), rs.getString("customer_name"),
						rs.getString("warehouse_code"), rs.getLong("total"), rs.getString("currency"),
						rs.getTimestamp("created_at").toInstant()),
				tenantId, statusName, statusName, afterTime, afterTime, afterId, limit + 1);
		return Page.of(rows, limit, o -> o.createdAt() + "," + o.id());
	}

	@Transactional(readOnly = true)
	public Order get(UUID id) {
		return orders.find(TenantContext.required().tenantId(), id).orElseThrow(OrderStore::notFound);
	}

	// --- Draft --------------------------------------------------------------------------------

	/**
	 * Creates a draft and returns its id. The item's SKU, name, unit and price and the tenant's tax
	 * rate are copied onto the order here; from then on the order does not look at the master data
	 * again.
	 *
	 * <p>The order number is taken as late as possible. Taking it locks the tenant's number series
	 * until this transaction ends, which is what keeps the series free of gaps, so everything that
	 * can fail or take time is done before, and only the inserts follow.
	 */
	@Transactional
	public UUID create(Draft draft) {
		TenantContext.Scope scope = TenantContext.required();
		Priced priced = price(scope.tenantId(), draft);
		String orderNo = numbers.next("SO");
		UUID id = jdbc.queryForObject("""
				INSERT INTO sales_orders (tenant_id, order_no, customer_id, warehouse_id, currency, tax_rate_bps,
				    subtotal, tax, total, note, created_by)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
				UUID.class, scope.tenantId(), orderNo, draft.customerId(), draft.warehouseId(), priced.currency(),
				priced.taxRateBps(), priced.subtotal(), priced.tax(), priced.total(), draft.note(), scope.userId());
		insertLines(scope.tenantId(), id, priced.lines());
		auditLog.record("ORDER_CREATED", TARGET, id.toString(), null, state(OrderStatus.DRAFT, orderNo, priced));
		return id;
	}

	/**
	 * Replaces a draft's content. Prices and the tax rate are copied again, as in {@link #create}:
	 * a draft shows today's figures each time it is saved and is frozen when it is submitted.
	 */
	@Transactional
	public Order update(UUID id, Draft draft, int version) {
		UUID tenantId = TenantContext.required().tenantId();
		Order before = orders.lock(tenantId, id);
		if (before.status() != OrderStatus.DRAFT) {
			throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_DRAFT", "Only a draft can be edited");
		}
		requireVersion(before, version);
		Priced priced = price(tenantId, draft);
		orders.transition(tenantId, before, OrderStatus.DRAFT, """
				customer_id = ?, warehouse_id = ?, currency = ?, tax_rate_bps = ?, subtotal = ?, tax = ?, total = ?, note = ?""",
				draft.customerId(), draft.warehouseId(), priced.currency(), priced.taxRateBps(), priced.subtotal(),
				priced.tax(), priced.total(), draft.note());
		jdbc.update("DELETE FROM sales_order_lines WHERE tenant_id = ? AND order_id = ?", tenantId, id);
		insertLines(tenantId, id, priced.lines());
		auditLog.record("ORDER_UPDATED", TARGET, id.toString(), state(before), state(OrderStatus.DRAFT, before.orderNo(), priced));
		return get(id);
	}

	// --- Submission and approval --------------------------------------------------------------

	/**
	 * Sends a draft on. It is confirmed at once unless a second person has to look at it: when its
	 * total is above the tenant's approval limit, or when it would take the customer's credit
	 * exposure above the customer's credit limit. The reasons are stored on the order.
	 *
	 * <p>Credit exposure is what the customer owes plus what they are about to owe: the open
	 * balance of their invoices (total − paid − credited), plus the value not yet invoiced of
	 * their other orders. For an order that can still ship that is everything ordered and not yet
	 * invoiced; for a closed order only what was shipped and not yet invoiced. The value includes
	 * tax at the order's own rate. Money the customer has paid without it being applied to an
	 * invoice does not lower the figure.
	 *
	 * <p>The customer row is locked while the figures are added up, so two orders of one
	 * customer submitted at the same moment cannot both fit into the same remaining credit.
	 */
	@Transactional
	public Order submit(UUID id, int version) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		Order order = orders.lock(tenantId, id);
		require(order, OrderStatus.DRAFT);
		requireVersion(order, version);

		// Locking the customer row comes first and alone, so the sums below are read after the wait.
		String customerStatus = jdbc.queryForObject(
				"SELECT status FROM customers WHERE tenant_id = ? AND id = ? FOR NO KEY UPDATE", String.class, tenantId, order.customerId());
		if (!"ACTIVE".equals(customerStatus)) {
			throw new ApiException(HttpStatus.CONFLICT, "CUSTOMER_INACTIVE", "The customer is inactive");
		}
		Map<String, Object> figures = jdbc.queryForMap("""
				SELECT (SELECT credit_limit FROM customers WHERE tenant_id = ? AND id = ?) AS credit_limit,
				       (SELECT order_approval_limit FROM tenants WHERE id = ?) AS approval_limit,
				       (SELECT coalesce(sum(total - paid_amount - credited_amount), 0)::bigint FROM invoices
				        WHERE tenant_id = ? AND customer_id = ?) AS receivables,
				       (SELECT coalesce(sum(u.subtotal + (u.subtotal * o.tax_rate_bps + 5000) / 10000), 0)::bigint
				        FROM sales_orders o
				        JOIN LATERAL (
				            SELECT coalesce(sum(l.unit_price * (CASE WHEN o.status IN (%s) THEN l.quantity ELSE l.shipped_qty END
				                       - l.invoiced_qty - (l.returned_qty - l.credited_qty))), 0)::bigint AS subtotal
				            FROM sales_order_lines l WHERE l.tenant_id = o.tenant_id AND l.order_id = o.id) u ON true
				        WHERE o.tenant_id = ? AND o.customer_id = ? AND o.id <> ? AND o.status IN (%s, 'CLOSED')) AS unbilled,
				       (SELECT count(*) FROM sales_order_lines l JOIN items i ON i.tenant_id = l.tenant_id AND i.id = l.item_id
				        WHERE l.tenant_id = ? AND l.order_id = ? AND i.status <> 'ACTIVE') AS inactive_items""".formatted(OPEN_STATUSES, OPEN_STATUSES),
				tenantId, order.customerId(), tenantId, tenantId, order.customerId(), tenantId, order.customerId(), id, tenantId, id);
		if (((Number) figures.get("inactive_items")).longValue() > 0) {
			throw new ApiException(HttpStatus.CONFLICT, "ITEM_INACTIVE", "The order contains an inactive item");
		}
		long creditLimit = ((Number) figures.get("credit_limit")).longValue();
		long approvalLimit = ((Number) figures.get("approval_limit")).longValue();
		long exposure = ((Number) figures.get("receivables")).longValue() + ((Number) figures.get("unbilled")).longValue();
		List<String> reasons = new ArrayList<>();
		if (order.total() > approvalLimit) {
			reasons.add("ORDER_LIMIT");
		}
		if (exposure + order.total() > creditLimit) {
			reasons.add("CREDIT_LIMIT");
		}
		OrderStatus next = reasons.isEmpty() ? OrderStatus.CONFIRMED : OrderStatus.PENDING_APPROVAL;
		orders.transition(tenantId, order, next, """
				approval_reasons = ?, submitted_by = ?, submitted_at = now(), rejection_reason = NULL""",
				reasons.isEmpty() ? null : String.join(",", reasons), scope.userId());

		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", next.name());
		after.put("approvalReasons", reasons);
		after.put("total", order.total());
		after.put("approvalLimit", approvalLimit);
		after.put("creditExposure", exposure);
		after.put("creditLimit", creditLimit);
		auditLog.record("ORDER_SUBMITTED", TARGET, id.toString(), Map.of("status", order.status().name()), after);
		if (next == OrderStatus.CONFIRMED) {
			allocateLocked(tenantId, order);
		}
		return get(id);
	}

	/**
	 * Confirms an order that waits for approval. The approver must be a different person from the
	 * one who wrote the order and the one who submitted it, whatever their role; the same rule is a
	 * CHECK constraint on the table.
	 */
	@Transactional
	public Order approve(UUID id, int version) {
		TenantContext.Scope scope = TenantContext.required();
		Order order = orders.lock(scope.tenantId(), id);
		require(order, OrderStatus.PENDING_APPROVAL);
		requireVersion(order, version);
		requireSecondPerson(order, scope.userId());
		orders.transition(scope.tenantId(), order, OrderStatus.CONFIRMED, "approved_by = ?, approved_at = now()", scope.userId());
		auditLog.record("ORDER_APPROVED", TARGET, id.toString(), Map.of("status", order.status().name()),
				Map.of("status", OrderStatus.CONFIRMED.name(), "approvalReasons", order.approvalReasons()));
		allocateLocked(scope.tenantId(), order);
		return get(id);
	}

	/** Sends an order that waits for approval back to its author as a draft, with the reason. */
	@Transactional
	public Order reject(UUID id, int version, String reason) {
		TenantContext.Scope scope = TenantContext.required();
		Order order = orders.lock(scope.tenantId(), id);
		require(order, OrderStatus.PENDING_APPROVAL);
		requireVersion(order, version);
		requireSecondPerson(order, scope.userId());
		orders.transition(scope.tenantId(), order, OrderStatus.DRAFT, "rejection_reason = ?", reason);
		auditLog.record("ORDER_REJECTED", TARGET, id.toString(), Map.of("status", order.status().name()),
				Map.of("status", OrderStatus.DRAFT.name(), "reason", reason));
		return get(id);
	}

	// --- Allocation ---------------------------------------------------------------------------

	/**
	 * Reserves stock for whatever the order still lacks, as far as stock is free. Run again after
	 * a receipt to fill a backorder. Running it when nothing is free changes nothing.
	 */
	@Transactional
	public Order allocate(UUID id) {
		UUID tenantId = TenantContext.required().tenantId();
		Order order = orders.lock(tenantId, id);
		require(order, OrderStatus.CONFIRMED, OrderStatus.PARTIALLY_SHIPPED);
		if (allocateLocked(tenantId, order)) {
			orders.touch(tenantId, order);
		}
		return get(id);
	}

	/**
	 * The caller holds the order's row lock. Lines are taken in item id order, here and wherever
	 * else an order touches several stock rows, so two orders that want the same items wait for
	 * each other instead of deadlocking.
	 */
	private boolean allocateLocked(UUID tenantId, Order order) {
		List<Map<String, Object>> allocated = new ArrayList<>();
		for (OrderLine line : byItem(order.lines())) {
			long wanted = line.quantity() - line.shippedQty() - line.reservedQty();
			if (wanted <= 0) {
				continue;
			}
			long reserved = inventory.reserveAvailable(line.itemId(), order.warehouseId(), wanted, TARGET, order.orderNo());
			if (reserved > 0) {
				orders.addReserved(tenantId, line.id(), reserved);
			}
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("sku", line.sku());
			entry.put("allocated", reserved);
			entry.put("backordered", wanted - reserved);
			allocated.add(entry);
		}
		boolean any = allocated.stream().anyMatch(entry -> (long) entry.get("allocated") > 0);
		if (any) {
			auditLog.record("ORDER_ALLOCATED", TARGET, order.id().toString(), null, Map.of("lines", allocated));
		}
		return any;
	}

	// --- Cancellation and close ---------------------------------------------------------------

	/** Stops an order nothing has shipped from and gives its reservations back. */
	@Transactional
	public Order cancel(UUID id, int version, String reason) {
		return end(id, version, reason, OrderStatus.CANCELLED, "ORDER_CANCELLED",
				OrderStatus.DRAFT, OrderStatus.PENDING_APPROVAL, OrderStatus.CONFIRMED);
	}

	/** Ends a partially shipped order: what has shipped stays shipped, the rest of the reservation is given back. */
	@Transactional
	public Order close(UUID id, int version, String reason) {
		return end(id, version, reason, OrderStatus.CLOSED, "ORDER_CLOSED", OrderStatus.PARTIALLY_SHIPPED);
	}

	private Order end(UUID id, int version, String reason, OrderStatus next, String action, OrderStatus... from) {
		UUID tenantId = TenantContext.required().tenantId();
		Order order = orders.lock(tenantId, id);
		require(order, from);
		requireVersion(order, version);
		long released = 0;
		for (OrderLine line : byItem(order.lines())) {
			if (line.reservedQty() > 0) {
				inventory.unreserve(line.itemId(), order.warehouseId(), line.reservedQty(), TARGET, order.orderNo());
				orders.clearReserved(tenantId, line.id(), line.reservedQty());
				released += line.reservedQty();
			}
		}
		orders.transition(tenantId, order, next, "close_reason = ?, closed_at = now()", reason);
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("status", next.name());
		after.put("reason", reason);
		after.put("releasedQuantity", released);
		auditLog.record(action, TARGET, id.toString(), Map.of("status", order.status().name()), after);
		return get(id);
	}

	// --- Rules --------------------------------------------------------------------------------

	static List<OrderLine> byItem(List<OrderLine> lines) {
		List<OrderLine> sorted = new ArrayList<>(lines);
		sorted.sort(Comparator.comparing(OrderLine::itemId));
		return sorted;
	}

	static void require(Order order, OrderStatus... allowed) {
		if (!Set.of(allowed).contains(order.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
					"An order in status " + order.status() + " does not allow this action");
		}
	}

	private static void requireVersion(Order order, int version) {
		if (order.version() != version) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", "The order was changed by someone else; reload and retry");
		}
	}

	private static void requireSecondPerson(Order order, UUID actor) {
		if (actor.equals(order.createdBy()) || actor.equals(order.submittedBy())) {
			throw new ApiException(HttpStatus.CONFLICT, "SELF_APPROVAL",
					"An order cannot be approved or rejected by the person who wrote or submitted it");
		}
	}

	private static ApiException invalid(String message) {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
	}

	/** Tax on the order's subtotal, rounded half up to a whole minor unit. Computed once per order, not per line. */
	static long tax(long subtotal, int taxRateBps) {
		return BigInteger.valueOf(subtotal).multiply(BigInteger.valueOf(taxRateBps)).add(BigInteger.valueOf(5_000))
				.divide(BigInteger.valueOf(10_000)).longValueExact();
	}

	/** Checks the draft against the master data as it is now and copies what the order keeps. */
	private Priced price(UUID tenantId, Draft draft) {
		if (draft.lines() == null || draft.lines().isEmpty() || draft.lines().size() > MAX_LINES) {
			throw invalid("An order needs between 1 and " + MAX_LINES + " lines");
		}
		Set<UUID> itemIds = new HashSet<>();
		for (LineRequest line : draft.lines()) {
			if (line.quantity() <= 0 || line.quantity() > MAX_LINE_QUANTITY || !itemIds.add(line.itemId())) {
				throw invalid("Each item may appear once, with a positive quantity");
			}
		}
		Map<String, Object> context = jdbc.queryForMap("""
				SELECT t.currency, t.tax_rate_bps, c.status AS customer_status, c.code AS customer_code, w.code AS warehouse_code
				FROM tenants t
				LEFT JOIN customers c ON c.tenant_id = t.id AND c.id = ?
				LEFT JOIN warehouses w ON w.tenant_id = t.id AND w.id = ?
				WHERE t.id = ?""", draft.customerId(), draft.warehouseId(), tenantId);
		if (context.get("customer_status") == null) {
			throw new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "No such customer in this tenant");
		}
		if (!"ACTIVE".equals(context.get("customer_status"))) {
			throw new ApiException(HttpStatus.CONFLICT, "CUSTOMER_INACTIVE", "The customer is inactive");
		}
		if (context.get("warehouse_code") == null) {
			throw new ApiException(HttpStatus.NOT_FOUND, "WAREHOUSE_NOT_FOUND", "No such warehouse in this tenant");
		}
		List<Object> args = new ArrayList<>();
		args.add(tenantId);
		args.addAll(itemIds);
		Map<UUID, Map<String, Object>> items = new HashMap<>();
		jdbc.queryForList("SELECT id, sku, name, unit, unit_price, status FROM items WHERE tenant_id = ? AND id IN ("
				+ String.join(", ", Collections.nCopies(itemIds.size(), "?")) + ")", args.toArray())
				.forEach(row -> items.put((UUID) row.get("id"), row));

		List<PricedLine> lines = new ArrayList<>();
		BigInteger subtotal = BigInteger.ZERO;
		for (LineRequest line : draft.lines()) {
			Map<String, Object> item = items.get(line.itemId());
			if (item == null) {
				throw new ApiException(HttpStatus.NOT_FOUND, "ITEM_NOT_FOUND", "No such item in this tenant");
			}
			if (!"ACTIVE".equals(item.get("status"))) {
				throw new ApiException(HttpStatus.CONFLICT, "ITEM_INACTIVE", "Item " + item.get("sku") + " is inactive");
			}
			long unitPrice = ((Number) item.get("unit_price")).longValue();
			BigInteger lineTotal = BigInteger.valueOf(unitPrice).multiply(BigInteger.valueOf(line.quantity()));
			subtotal = subtotal.add(lineTotal);
			if (subtotal.compareTo(BigInteger.valueOf(MAX_TOTAL)) > 0) {
				throw invalid("The order total is too large");
			}
			lines.add(new PricedLine(line.itemId(), (String) item.get("sku"), (String) item.get("name"),
					(String) item.get("unit"), unitPrice, line.quantity(), lineTotal.longValueExact()));
		}
		int taxRateBps = ((Number) context.get("tax_rate_bps")).intValue();
		long tax = tax(subtotal.longValueExact(), taxRateBps);
		return new Priced((String) context.get("customer_code"), (String) context.get("warehouse_code"),
				((String) context.get("currency")).strip(), taxRateBps, subtotal.longValueExact(), tax,
				subtotal.longValueExact() + tax, lines);
	}

	private void insertLines(UUID tenantId, UUID orderId, List<PricedLine> lines) {
		List<Object[]> rows = new ArrayList<>();
		for (int i = 0; i < lines.size(); i++) {
			PricedLine line = lines.get(i);
			rows.add(new Object[] {tenantId, orderId, i + 1, line.itemId(), line.sku(), line.name(), line.unit(),
					line.unitPrice(), line.quantity(), line.lineTotal()});
		}
		jdbc.batchUpdate("""
				INSERT INTO sales_order_lines (tenant_id, order_id, line_no, item_id, sku, item_name, unit, unit_price,
				    quantity, line_total)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", rows);
	}

	private static Map<String, Object> state(Order order) {
		return state(order.status(), order.orderNo(), order.customerCode(), order.warehouseCode(), order.taxRateBps(),
				order.subtotal(), order.tax(), order.total(), order.lines().stream()
						.map(line -> Map.<String, Object>of("sku", line.sku(), "quantity", line.quantity(), "unitPrice", line.unitPrice()))
						.toList());
	}

	private static Map<String, Object> state(OrderStatus status, String orderNo, Priced priced) {
		return state(status, orderNo, priced.customerCode(), priced.warehouseCode(), priced.taxRateBps(), priced.subtotal(),
				priced.tax(), priced.total(), priced.lines().stream()
						.map(line -> Map.<String, Object>of("sku", line.sku(), "quantity", line.quantity(), "unitPrice", line.unitPrice()))
						.toList());
	}

	private static Map<String, Object> state(OrderStatus status, String orderNo, String customer, String warehouse,
			int taxRateBps, long subtotal, long tax, long total, List<Map<String, Object>> lines) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("status", status.name());
		map.put("orderNo", orderNo);
		map.put("customer", customer);
		map.put("warehouse", warehouse);
		map.put("taxRateBps", taxRateBps);
		map.put("subtotal", subtotal);
		map.put("tax", tax);
		map.put("total", total);
		map.put("lines", lines);
		return map;
	}
}
