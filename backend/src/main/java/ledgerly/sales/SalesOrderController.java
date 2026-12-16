package ledgerly.sales;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import ledgerly.identity.Permission;
import ledgerly.platform.Idempotency;
import ledgerly.platform.Page;
import ledgerly.sales.SalesOrderService.Order;
import ledgerly.sales.SalesOrderService.OrderStatus;
import ledgerly.sales.ShipmentService.LineQuantity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reading orders is open to every member of the tenant. Writing is split by duty: sales writes
 * and submits ({@code sales:order}), a second person approves ({@code sales:approve}), the
 * warehouse ships and takes returns ({@code inventory:ship}).
 *
 * <p>Actions a person decides on what they see on screen (submit, approve, reject, cancel, close)
 * carry the version they saw. Shipments and returns carry an idempotency key instead.
 */
@RestController
class SalesOrderController {
	private static final String ORDER = "hasAuthority('" + Permission.SALES_ORDER + "')";
	private static final String APPROVE = "hasAuthority('" + Permission.SALES_APPROVE + "')";
	private static final String SHIP = "hasAuthority('" + Permission.INVENTORY_SHIP + "')";

	record LineRequest(@NotNull UUID itemId, @NotNull @Min(1) @Max(SalesOrderService.MAX_LINE_QUANTITY) Long quantity) {}

	record DraftRequest(@NotNull UUID customerId, @NotNull UUID warehouseId, @Size(max = 500) String note,
			@NotEmpty @Size(max = SalesOrderService.MAX_LINES) List<@Valid @NotNull LineRequest> lines, Integer version) {
		SalesOrderService.Draft draft() {
			return new SalesOrderService.Draft(customerId, warehouseId, note == null || note.isBlank() ? null : note.strip(),
					lines.stream().map(line -> new SalesOrderService.LineRequest(line.itemId(), line.quantity())).toList());
		}
	}

	record VersionRequest(@NotNull Integer version) {}

	record ReasonRequest(@NotNull Integer version, @NotBlank @Size(max = 200) String reason) {}

	record QuantityRequest(@NotNull UUID lineId, @NotNull @Min(1) @Max(SalesOrderService.MAX_LINE_QUANTITY) Long quantity) {}

	record ShipmentRequest(@NotEmpty @Size(max = SalesOrderService.MAX_LINES) List<@Valid @NotNull QuantityRequest> lines) {}

	record ReturnRequest(@NotBlank @Size(max = 200) String reason,
			@NotEmpty @Size(max = SalesOrderService.MAX_LINES) List<@Valid @NotNull QuantityRequest> lines) {}

	private final SalesOrderService orders;
	private final ShipmentService shipments;
	private final OrderTimeline timeline;

	SalesOrderController(SalesOrderService orders, ShipmentService shipments, OrderTimeline timeline) {
		this.orders = orders;
		this.shipments = shipments;
		this.timeline = timeline;
	}

	@GetMapping("/api/orders")
	Page<SalesOrderService.OrderSummary> list(@RequestParam(required = false) OrderStatus status,
			@RequestParam(required = false) String after, @RequestParam(defaultValue = "50") int limit) {
		return orders.list(status, after, Page.clamp(limit));
	}

	@GetMapping("/api/orders/{id}")
	Order get(@PathVariable UUID id) {
		return orders.get(id);
	}

	@GetMapping("/api/orders/{id}/timeline")
	List<OrderTimeline.Entry> timeline(@PathVariable UUID id) {
		return timeline.of(id);
	}

	@GetMapping("/api/orders/{id}/shipments")
	List<ShipmentService.Shipment> shipments(@PathVariable UUID id) {
		return shipments.shipments(id);
	}

	@GetMapping("/api/orders/{id}/returns")
	List<ShipmentService.SalesReturn> returns(@PathVariable UUID id) {
		return shipments.returns(id);
	}

	@PostMapping("/api/orders")
	@ResponseStatus(HttpStatus.CREATED)
	@PreAuthorize(ORDER)
	Order create(@Valid @RequestBody DraftRequest body) {
		// Read back after the creating transaction has ended, so the number series is not held for the read.
		return orders.get(orders.create(body.draft()));
	}

	@PutMapping("/api/orders/{id}")
	@PreAuthorize(ORDER)
	Order update(@PathVariable UUID id, @Valid @RequestBody DraftRequest body) {
		if (body.version() == null) {
			throw new ledgerly.platform.ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Send the version you are editing");
		}
		return orders.update(id, body.draft(), body.version());
	}

	@PostMapping("/api/orders/{id}/submit")
	@PreAuthorize(ORDER)
	Order submit(@PathVariable UUID id, @Valid @RequestBody VersionRequest body) {
		return orders.submit(id, body.version());
	}

	@PostMapping("/api/orders/{id}/approve")
	@PreAuthorize(APPROVE)
	Order approve(@PathVariable UUID id, @Valid @RequestBody VersionRequest body) {
		return orders.approve(id, body.version());
	}

	@PostMapping("/api/orders/{id}/reject")
	@PreAuthorize(APPROVE)
	Order reject(@PathVariable UUID id, @Valid @RequestBody ReasonRequest body) {
		return orders.reject(id, body.version(), body.reason().strip());
	}

	/** Sales may allocate their order; so may the warehouse, typically right after a receipt. */
	@PostMapping("/api/orders/{id}/allocate")
	@PreAuthorize("hasAnyAuthority('" + Permission.SALES_ORDER + "', '" + Permission.INVENTORY_SHIP + "')")
	Order allocate(@PathVariable UUID id) {
		return orders.allocate(id);
	}

	@PostMapping("/api/orders/{id}/cancel")
	@PreAuthorize(ORDER)
	Order cancel(@PathVariable UUID id, @Valid @RequestBody ReasonRequest body) {
		return orders.cancel(id, body.version(), body.reason().strip());
	}

	@PostMapping("/api/orders/{id}/close")
	@PreAuthorize(ORDER)
	Order close(@PathVariable UUID id, @Valid @RequestBody ReasonRequest body) {
		return orders.close(id, body.version(), body.reason().strip());
	}

	/** 201 when the shipment was posted, 200 when the key was a repeat and the original is returned. */
	@PostMapping("/api/orders/{id}/shipments")
	@PreAuthorize(SHIP)
	ResponseEntity<ShipmentService.Shipment> ship(@PathVariable UUID id,
			@RequestHeader(value = Idempotency.HEADER, required = false) String key, @Valid @RequestBody ShipmentRequest body) {
		return reply(shipments.ship(id, quantities(body.lines()), Idempotency.parse(key)));
	}

	@PostMapping("/api/shipments/{id}/returns")
	@PreAuthorize(SHIP)
	ResponseEntity<ShipmentService.SalesReturn> returnGoods(@PathVariable UUID id,
			@RequestHeader(value = Idempotency.HEADER, required = false) String key, @Valid @RequestBody ReturnRequest body) {
		return reply(shipments.returnGoods(id, body.reason().strip(), quantities(body.lines()), Idempotency.parse(key)));
	}

	private static List<LineQuantity> quantities(List<QuantityRequest> lines) {
		return lines.stream().map(line -> new LineQuantity(line.lineId(), line.quantity())).toList();
	}

	private static <T> ResponseEntity<T> reply(ShipmentService.Posted<T> posted) {
		return ResponseEntity.status(posted.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(posted.document());
	}
}