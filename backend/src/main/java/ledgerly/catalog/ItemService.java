package ledgerly.catalog;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.platform.ApiException;
import ledgerly.platform.Page;
import ledgerly.platform.TenantContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ItemService {
	/** {@code unitPrice} is in minor currency units. */
	public record Item(UUID id, String sku, String name, String unit, long unitPrice, String status, int version,
			Instant createdAt, Instant updatedAt) {}

	public record NewItem(String sku, String name, String unit, long unitPrice) {}

	public record ItemChange(String name, String unit, long unitPrice, String status, int version) {}

	private static final String COLUMNS = "id, sku, name, unit, unit_price, status, version, created_at, updated_at";
	private static final RowMapper<Item> MAPPER = (rs, i) -> new Item(rs.getObject("id", UUID.class), rs.getString("sku"),
			rs.getString("name"), rs.getString("unit"), rs.getLong("unit_price"), rs.getString("status"),
			rs.getInt("version"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;
	private final AuditLog auditLog;

	ItemService(JdbcTemplate jdbc, AuditLog auditLog) {
		this.jdbc = jdbc;
		this.auditLog = auditLog;
	}

	/** Ordered by SKU; {@code afterSku} is the last SKU of the previous page. */
	@Transactional(readOnly = true)
	public Page<Item> list(String search, String afterSku, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String term = search == null ? "" : search.strip();
		String pattern = Page.contains(term);
		List<Item> rows = jdbc.query("SELECT " + COLUMNS + """
				 FROM items
				WHERE tenant_id = ? AND sku > ? AND (? = '' OR sku ILIKE ? ESCAPE '\\' OR name ILIKE ? ESCAPE '\\')
				ORDER BY sku LIMIT ?""",
				MAPPER, tenantId, afterSku == null ? "" : afterSku, term, pattern, pattern, limit + 1);
		return Page.of(rows, limit, Item::sku);
	}

	@Transactional(readOnly = true)
	public Item get(UUID id) {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("SELECT " + COLUMNS + " FROM items WHERE tenant_id = ? AND id = ?", MAPPER, tenantId, id)
				.stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ITEM_NOT_FOUND", "No such item in this tenant"));
	}

	@Transactional
	public Item create(NewItem item) {
		UUID tenantId = TenantContext.required().tenantId();
		UUID id;
		try {
			id = jdbc.queryForObject("INSERT INTO items (tenant_id, sku, name, unit, unit_price) VALUES (?, ?, ?, ?, ?) RETURNING id",
					UUID.class, tenantId, item.sku(), item.name(), item.unit(), item.unitPrice());
		} catch (DuplicateKeyException e) {
			throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_CODE", "An item with this SKU already exists");
		}
		Item created = get(id);
		auditLog.record("ITEM_CREATED", "ITEM", id.toString(), null, state(created));
		return created;
	}

	/** Optimistic update: zero rows match if someone else saved since the caller read {@code version}. */
	@Transactional
	public Item update(UUID id, ItemChange change) {
		Item before = get(id);
		int updated = jdbc.update("""
				UPDATE items SET name = ?, unit = ?, unit_price = ?, status = ?, version = version + 1, updated_at = now()
				WHERE tenant_id = ? AND id = ? AND version = ?""",
				change.name(), change.unit(), change.unitPrice(), change.status(), TenantContext.required().tenantId(), id,
				change.version());
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", "The item was changed by someone else; reload and retry");
		}
		Item after = get(id);
		auditLog.record("ITEM_UPDATED", "ITEM", id.toString(), state(before), state(after));
		return after;
	}

	private static Map<String, Object> state(Item item) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("sku", item.sku());
		map.put("name", item.name());
		map.put("unit", item.unit());
		map.put("unitPrice", item.unitPrice());
		map.put("status", item.status());
		return map;
	}
}
