package ledgerly.inventory;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import ledgerly.identity.Permission;
import ledgerly.platform.ApiException;
import ledgerly.platform.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reading stock is open to every member of the tenant; changing it needs {@code inventory:adjust}. */
@RestController
class InventoryController {
	static final String IDEMPOTENCY_KEY = "Idempotency-Key";

	record ReceiptRequest(@NotNull UUID itemId, @NotNull UUID warehouseId,
			@NotNull @Min(1) @Max(InventoryService.MAX_QUANTITY) Long quantity, @Size(max = 200) String reason) {}

	record AdjustmentRequest(@NotNull UUID itemId, @NotNull UUID warehouseId,
			@NotNull @Min(-InventoryService.MAX_QUANTITY) @Max(InventoryService.MAX_QUANTITY) Long quantity,
			@NotBlank @Size(max = 200) String reason) {}

	private final InventoryService inventory;

	InventoryController(InventoryService inventory) {
		this.inventory = inventory;
	}

	@PostMapping("/api/inventory/receipts")
	@PreAuthorize("hasAuthority('" + Permission.INVENTORY_ADJUST + "')")
	ResponseEntity<InventoryService.Movement> receipt(@RequestHeader(value = IDEMPOTENCY_KEY, required = false) String key,
			@Valid @RequestBody ReceiptRequest body) {
		return reply(inventory.receive(body.itemId(), body.warehouseId(), body.quantity(), body.reason(), parse(key)));
	}

	@PostMapping("/api/inventory/adjustments")
	@PreAuthorize("hasAuthority('" + Permission.INVENTORY_ADJUST + "')")
	ResponseEntity<InventoryService.Movement> adjustment(@RequestHeader(value = IDEMPOTENCY_KEY, required = false) String key,
			@Valid @RequestBody AdjustmentRequest body) {
		return reply(inventory.adjust(body.itemId(), body.warehouseId(), body.quantity(), body.reason(), parse(key)));
	}

	@GetMapping("/api/inventory/balances")
	Page<InventoryService.Balance> balances(@RequestParam(required = false) UUID itemId,
			@RequestParam(required = false) UUID warehouseId, @RequestParam(required = false) String after,
			@RequestParam(defaultValue = "50") int limit) {
		return inventory.balances(itemId, warehouseId, after, Page.clamp(limit));
	}

	@GetMapping("/api/inventory/movements")
	Page<InventoryService.Movement> movements(@RequestParam(required = false) UUID itemId,
			@RequestParam(required = false) UUID warehouseId, @RequestParam(required = false) Long before,
			@RequestParam(defaultValue = "50") int limit) {
		return inventory.movements(itemId, warehouseId, before, Page.clamp(limit));
	}

	/** 201 when stock moved, 200 when the key was a repeat and the original movement is returned. */
	private static ResponseEntity<InventoryService.Movement> reply(InventoryService.Result result) {
		return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(result.movement());
	}

	private static UUID parse(String key) {
		try {
			return UUID.fromString(key == null ? "" : key.strip());
		} catch (IllegalArgumentException e) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
					"Send an " + IDEMPOTENCY_KEY + " header containing a UUID");
		}
	}
}
