package ledgerly.inventory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ledgerly.inventory.InventoryService.Balance;
import ledgerly.inventory.InventoryService.Movement;
import ledgerly.inventory.InventoryService.MovementType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Every statement that changes a balance carries its own guard in the WHERE clause. The database
 * evaluates the guard and applies the change as one step under the row lock, so there is no gap
 * between "check" and "write" for another transaction to slip into.
 */
@Repository
class InventoryRepository {
	record Stored(Movement movement, String requestHash) {}

	record Quantities(long onHand, long reserved) {}

	record Draft(UUID itemId, UUID warehouseId, MovementType type, long quantity, String reason, String referenceType,
			String referenceId, UUID idempotencyKey, String requestHash) {}

	private static final String MOVEMENT_COLUMNS = """
			m.id, m.item_id, i.sku, m.warehouse_id, w.code AS warehouse_code, m.type, m.quantity, m.on_hand_after,
			m.reserved_after, m.reason, m.reference_type, m.reference_id, m.idempotency_key, m.request_hash,
			m.actor_user_id, m.request_id, m.created_at""";
	private static final String MOVEMENT_JOINS = " JOIN items i ON i.tenant_id = m.tenant_id AND i.id = m.item_id"
			+ " JOIN warehouses w ON w.tenant_id = m.tenant_id AND w.id = m.warehouse_id";

	private final JdbcTemplate jdbc;

	InventoryRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Makes requests that carry the same idempotency key run one after another. The lock is released
	 * when the transaction ends, so a waiting retry then sees the first attempt's committed ledger row.
	 */
	void lockIdempotencyKey(UUID tenantId, UUID key) {
		jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", (rs, i) -> 0, tenantId + ":" + key);
	}

	Optional<Stored> findByIdempotencyKey(UUID tenantId, UUID key) {
		return jdbc.query("SELECT " + MOVEMENT_COLUMNS + " FROM stock_movements m" + MOVEMENT_JOINS
				+ " WHERE m.tenant_id = ? AND m.idempotency_key = ?", InventoryRepository::stored, tenantId, key)
				.stream().findFirst();
	}

	boolean itemExists(UUID tenantId, UUID itemId) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM items WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, itemId));
	}

	boolean warehouseExists(UUID tenantId, UUID warehouseId) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM warehouses WHERE tenant_id = ? AND id = ?)", Boolean.class, tenantId, warehouseId));
	}

	/** The balance row must exist before the guarded UPDATEs below can match it. */
	void ensureBalance(UUID tenantId, UUID itemId, UUID warehouseId) {
		jdbc.update("INSERT INTO stock_balances (tenant_id, item_id, warehouse_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
				tenantId, itemId, warehouseId);
	}

	/** Refuses a change that would leave less on hand than is reserved (and therefore less than zero). */
	Optional<Quantities> changeOnHand(UUID tenantId, UUID itemId, UUID warehouseId, long delta) {
		return jdbc.query("""
				UPDATE stock_balances SET on_hand = on_hand + ?, updated_at = now()
				WHERE tenant_id = ? AND item_id = ? AND warehouse_id = ? AND on_hand + ? >= reserved
				RETURNING on_hand, reserved""",
				InventoryRepository::quantities, delta, tenantId, itemId, warehouseId, delta).stream().findFirst();
	}

	/** Succeeds only while that much stock is still unreserved. */
	Optional<Quantities> reserve(UUID tenantId, UUID itemId, UUID warehouseId, long quantity) {
		return jdbc.query("""
				UPDATE stock_balances SET reserved = reserved + ?, updated_at = now()
				WHERE tenant_id = ? AND item_id = ? AND warehouse_id = ? AND on_hand - reserved >= ?
				RETURNING on_hand, reserved""",
				InventoryRepository::quantities, quantity, tenantId, itemId, warehouseId, quantity).stream().findFirst();
	}

	/** Succeeds only if at least that much is currently reserved. */
	Optional<Quantities> release(UUID tenantId, UUID itemId, UUID warehouseId, long quantity) {
		return jdbc.query("""
				UPDATE stock_balances SET reserved = reserved - ?, updated_at = now()
				WHERE tenant_id = ? AND item_id = ? AND warehouse_id = ? AND reserved >= ?
				RETURNING on_hand, reserved""",
				InventoryRepository::quantities, quantity, tenantId, itemId, warehouseId, quantity).stream().findFirst();
	}

	/** Only reserved stock ships, so both figures go down together or not at all. */
	Optional<Quantities> ship(UUID tenantId, UUID itemId, UUID warehouseId, long quantity) {
		return jdbc.query("""
				UPDATE stock_balances SET on_hand = on_hand - ?, reserved = reserved - ?, updated_at = now()
				WHERE tenant_id = ? AND item_id = ? AND warehouse_id = ? AND reserved >= ?
				RETURNING on_hand, reserved""",
				InventoryRepository::quantities, quantity, quantity, tenantId, itemId, warehouseId, quantity).stream().findFirst();
	}

	/**
	 * Reserves up to {@code wanted} of what is free, in one statement: the balance row is locked,
	 * what is free is read from the locked row, and that much (at most {@code wanted}) is reserved.
	 * Empty when nothing is free or there is no balance row.
	 */
	Optional<Taken> reserveUpTo(UUID tenantId, UUID itemId, UUID warehouseId, long wanted) {
		return jdbc.query("""
				WITH current AS (
				    SELECT on_hand - reserved AS free FROM stock_balances
				    WHERE tenant_id = ? AND item_id = ? AND warehouse_id = ? FOR UPDATE
				)
				UPDATE stock_balances b SET reserved = b.reserved + least(?, current.free), updated_at = now()
				FROM current
				WHERE b.tenant_id = ? AND b.item_id = ? AND b.warehouse_id = ? AND current.free > 0
				RETURNING least(?, current.free) AS taken, b.on_hand, b.reserved""",
				(rs, i) -> new Taken(rs.getLong("taken"), quantities(rs, i)),
				tenantId, itemId, warehouseId, wanted, tenantId, itemId, warehouseId, wanted).stream().findFirst();
	}

	record Taken(long quantity, Quantities after) {}

	Movement insertMovement(UUID tenantId, UUID actorUserId, String requestId, Draft draft, Quantities after) {
		return jdbc.queryForObject("""
				WITH m AS (
				    INSERT INTO stock_movements (tenant_id, item_id, warehouse_id, type, quantity, on_hand_after, reserved_after,
				        reason, reference_type, reference_id, idempotency_key, request_hash, actor_user_id, request_id)
				    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				    RETURNING *
				)
				SELECT\s""" + MOVEMENT_COLUMNS + " FROM m" + MOVEMENT_JOINS,
				InventoryRepository::stored, tenantId, draft.itemId(), draft.warehouseId(), draft.type().name(),
				draft.quantity(), after.onHand(), after.reserved(), draft.reason(), draft.referenceType(), draft.referenceId(),
				draft.idempotencyKey(), draft.requestHash(), actorUserId, requestId).movement();
	}

	/** Ordered by (SKU, warehouse code); the cursor is the last pair of the previous page. */
	List<Balance> balances(UUID tenantId, UUID itemId, UUID warehouseId, String afterSku, String afterWarehouseCode, int limit) {
		return jdbc.query("""
				SELECT b.item_id, i.sku, i.name AS item_name, i.unit, b.warehouse_id, w.code AS warehouse_code,
				       b.on_hand, b.reserved, b.updated_at
				FROM stock_balances b
				JOIN items i ON i.tenant_id = b.tenant_id AND i.id = b.item_id
				JOIN warehouses w ON w.tenant_id = b.tenant_id AND w.id = b.warehouse_id
				WHERE b.tenant_id = ?
				  AND (?::uuid IS NULL OR b.item_id = ?::uuid)
				  AND (?::uuid IS NULL OR b.warehouse_id = ?::uuid)
				  AND (i.sku, w.code) > (?, ?)
				ORDER BY i.sku, w.code LIMIT ?""",
				(rs, n) -> new Balance(rs.getObject("item_id", UUID.class), rs.getString("sku"), rs.getString("item_name"),
						rs.getString("unit"), rs.getObject("warehouse_id", UUID.class), rs.getString("warehouse_code"),
						rs.getLong("on_hand"), rs.getLong("reserved"), rs.getLong("on_hand") - rs.getLong("reserved"),
						rs.getTimestamp("updated_at").toInstant()),
				tenantId, text(itemId), text(itemId), text(warehouseId), text(warehouseId), afterSku, afterWarehouseCode, limit);
	}

	/** Newest first; {@code beforeId} is the smallest id of the previous page. */
	List<Movement> movements(UUID tenantId, UUID itemId, UUID warehouseId, long beforeId, int limit) {
		return jdbc.query("SELECT " + MOVEMENT_COLUMNS + " FROM stock_movements m" + MOVEMENT_JOINS + """
				 WHERE m.tenant_id = ? AND m.id < ?
				  AND (?::uuid IS NULL OR m.item_id = ?::uuid)
				  AND (?::uuid IS NULL OR m.warehouse_id = ?::uuid)
				ORDER BY m.id DESC LIMIT ?""",
				(rs, n) -> stored(rs, n).movement(), tenantId, beforeId, text(itemId), text(itemId), text(warehouseId),
				text(warehouseId), limit);
	}

	private static String text(UUID id) {
		return id == null ? null : id.toString();
	}

	private static Quantities quantities(ResultSet rs, int row) throws SQLException {
		return new Quantities(rs.getLong("on_hand"), rs.getLong("reserved"));
	}

	private static Stored stored(ResultSet rs, int row) throws SQLException {
		Movement movement = new Movement(rs.getLong("id"), rs.getObject("item_id", UUID.class), rs.getString("sku"),
				rs.getObject("warehouse_id", UUID.class), rs.getString("warehouse_code"),
				MovementType.valueOf(rs.getString("type")), rs.getLong("quantity"), rs.getLong("on_hand_after"),
				rs.getLong("reserved_after"), rs.getString("reason"), rs.getString("reference_type"),
				rs.getString("reference_id"), rs.getObject("idempotency_key", UUID.class),
				rs.getObject("actor_user_id", UUID.class), rs.getString("request_id"),
				rs.getTimestamp("created_at").toInstant());
		return new Stored(movement, rs.getString("request_hash"));
	}
}
