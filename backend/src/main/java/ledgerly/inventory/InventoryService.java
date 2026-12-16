package ledgerly.inventory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ledgerly.inventory.InventoryRepository.Draft;
import ledgerly.inventory.InventoryRepository.Quantities;
import ledgerly.inventory.InventoryRepository.Stored;
import ledgerly.platform.ApiException;
import ledgerly.platform.Page;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only writer of stock. Each operation changes the balance row and appends the ledger row that
 * explains the change in one transaction, so the two can never disagree.
 *
 * <p>Every operation takes an idempotency key chosen by the caller. Repeating a call with the same
 * key and the same content returns the original ledger row and changes nothing; this is what makes
 * a retry after a timeout safe. A failed attempt records nothing, so its key may be used again.
 *
 * <p>The ledger is its own audit trail (actor, request id, quantities after the change), so stock
 * operations do not also write to the general audit log.
 */
@Service
public class InventoryService {
	/** Largest quantity one movement may carry; keeps sums far away from bigint overflow. */
	public static final long MAX_QUANTITY = 1_000_000_000_000L;

	public enum MovementType { RECEIPT, ADJUSTMENT, RESERVE, RELEASE }

	public record Movement(long id, UUID itemId, String sku, UUID warehouseId, String warehouseCode, MovementType type,
			long quantity, long onHandAfter, long reservedAfter, String reason, String referenceType, String referenceId,
			UUID idempotencyKey, UUID actorUserId, String requestId, Instant createdAt) {}

	/** {@code replayed} is true when the key had been used before and no stock moved this time. */
	public record Result(Movement movement, boolean replayed) {}

	public record Balance(UUID itemId, String sku, String itemName, String unit, UUID warehouseId, String warehouseCode,
			long onHand, long reserved, long available, Instant updatedAt) {}

	private final InventoryRepository repository;

	InventoryService(InventoryRepository repository) {
		this.repository = repository;
	}

	/** Adds stock that physically arrived. */
	@Transactional
	public Result receive(UUID itemId, UUID warehouseId, long quantity, String reason, UUID idempotencyKey) {
		requirePositive(quantity);
		return apply(new Draft(itemId, warehouseId, MovementType.RECEIPT, quantity, blankToNull(reason), null, null,
				idempotencyKey, null));
	}

	/** Corrects the on-hand figure up or down, for example after a count. A reason is mandatory. */
	@Transactional
	public Result adjust(UUID itemId, UUID warehouseId, long quantity, String reason, UUID idempotencyKey) {
		if (quantity == 0 || Math.abs(quantity) > MAX_QUANTITY || reason == null || reason.isBlank()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "An adjustment needs a non-zero quantity and a reason");
		}
		return apply(new Draft(itemId, warehouseId, MovementType.ADJUSTMENT, quantity, reason.strip(), null, null,
				idempotencyKey, null));
	}

	/**
	 * Sets stock aside for a document such as an order line. Joins the caller's transaction, so a
	 * reservation commits or rolls back together with the document that asked for it.
	 */
	@Transactional
	public Result reserve(UUID itemId, UUID warehouseId, long quantity, String referenceType, String referenceId,
			UUID idempotencyKey) {
		requirePositive(quantity);
		return apply(new Draft(itemId, warehouseId, MovementType.RESERVE, quantity, null, referenceType, referenceId,
				idempotencyKey, null));
	}

	/** Gives back stock that was reserved and will not be shipped. */
	@Transactional
	public Result release(UUID itemId, UUID warehouseId, long quantity, String referenceType, String referenceId,
			UUID idempotencyKey) {
		requirePositive(quantity);
		return apply(new Draft(itemId, warehouseId, MovementType.RELEASE, quantity, null, referenceType, referenceId,
				idempotencyKey, null));
	}

	@Transactional(readOnly = true)
	public Page<Balance> balances(UUID itemId, UUID warehouseId, String after, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String afterSku = "";
		String afterWarehouseCode = "";
		if (after != null && !after.isBlank()) {
			int comma = after.indexOf(',');
			if (comma < 0) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Malformed cursor");
			}
			afterSku = after.substring(0, comma);
			afterWarehouseCode = after.substring(comma + 1);
		}
		List<Balance> rows = repository.balances(tenantId, itemId, warehouseId, afterSku, afterWarehouseCode, limit + 1);
		// SKUs and warehouse codes cannot contain a comma, so the pair splits back unambiguously.
		return Page.of(rows, limit, b -> b.sku() + "," + b.warehouseCode());
	}

	@Transactional(readOnly = true)
	public Page<Movement> movements(UUID itemId, UUID warehouseId, Long beforeId, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		List<Movement> rows = repository.movements(tenantId, itemId, warehouseId,
				beforeId == null ? Long.MAX_VALUE : beforeId, limit + 1);
		return Page.of(rows, limit, m -> Long.toString(m.id()));
	}

	private Result apply(Draft incoming) {
		TenantContext.Scope scope = TenantContext.required();
		UUID tenantId = scope.tenantId();
		if (incoming.idempotencyKey() == null) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "An idempotency key is required");
		}
		Draft draft = new Draft(incoming.itemId(), incoming.warehouseId(), incoming.type(), incoming.quantity(),
				incoming.reason(), incoming.referenceType(), incoming.referenceId(), incoming.idempotencyKey(), hash(incoming));

		// From here until commit, no other request with this key can get past this line.
		repository.lockIdempotencyKey(tenantId, draft.idempotencyKey());
		Optional<Stored> earlier = repository.findByIdempotencyKey(tenantId, draft.idempotencyKey());
		if (earlier.isPresent()) {
			if (!earlier.get().requestHash().equals(draft.requestHash())) {
				throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
						"This idempotency key was already used for a different request");
			}
			return new Result(earlier.get().movement(), true);
		}

		if (!repository.itemExists(tenantId, draft.itemId())) {
			throw new ApiException(HttpStatus.NOT_FOUND, "ITEM_NOT_FOUND", "No such item in this tenant");
		}
		if (!repository.warehouseExists(tenantId, draft.warehouseId())) {
			throw new ApiException(HttpStatus.NOT_FOUND, "WAREHOUSE_NOT_FOUND", "No such warehouse in this tenant");
		}
		repository.ensureBalance(tenantId, draft.itemId(), draft.warehouseId());

		// Throwing rolls the transaction back, including the empty balance row created just above.
		Quantities after = switch (draft.type()) {
			case RECEIPT, ADJUSTMENT -> repository.changeOnHand(tenantId, draft.itemId(), draft.warehouseId(), draft.quantity())
					.orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK",
							"Not enough stock: the change would take the quantity on hand below zero or below what is reserved"));
			case RESERVE -> repository.reserve(tenantId, draft.itemId(), draft.warehouseId(), draft.quantity())
					.orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK",
							"Not enough unreserved stock"));
			case RELEASE -> repository.release(tenantId, draft.itemId(), draft.warehouseId(), draft.quantity())
					.orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_RESERVATION",
							"More than the reserved quantity cannot be released"));
		};
		Movement movement = repository.insertMovement(tenantId, scope.userId(), RequestIdFilter.current(), draft, after);
		return new Result(movement, false);
	}

	private static void requirePositive(long quantity) {
		if (quantity <= 0 || quantity > MAX_QUANTITY) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Quantity must be positive");
		}
	}

	private static String blankToNull(String text) {
		return text == null || text.isBlank() ? null : text.strip();
	}

	/** Fingerprint of everything that defines the request, so a reused key with other content is caught. */
	private static String hash(Draft draft) {
		String canonical = String.join("\n", draft.type().name(), String.valueOf(draft.itemId()),
				String.valueOf(draft.warehouseId()), Long.toString(draft.quantity()), String.valueOf(draft.reason()),
				String.valueOf(draft.referenceType()), String.valueOf(draft.referenceId()));
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
