package ledgerly.catalog;

import java.time.Instant;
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
public class WarehouseService {
	public record Warehouse(UUID id, String code, String name, int version, Instant createdAt, Instant updatedAt) {}

	public record NewWarehouse(String code, String name) {}

	public record WarehouseChange(String name, int version) {}

	private static final String COLUMNS = "id, code, name, version, created_at, updated_at";
	private static final RowMapper<Warehouse> MAPPER = (rs, i) -> new Warehouse(rs.getObject("id", UUID.class),
			rs.getString("code"), rs.getString("name"), rs.getInt("version"), rs.getTimestamp("created_at").toInstant(),
			rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;
	private final AuditLog auditLog;

	WarehouseService(JdbcTemplate jdbc, AuditLog auditLog) {
		this.jdbc = jdbc;
		this.auditLog = auditLog;
	}

	/** Ordered by code; {@code afterCode} is the last code of the previous page. */
	@Transactional(readOnly = true)
	public Page<Warehouse> list(String search, String afterCode, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String term = search == null ? "" : search.strip();
		String pattern = Page.contains(term);
		List<Warehouse> rows = jdbc.query("SELECT " + COLUMNS + """
				 FROM warehouses
				WHERE tenant_id = ? AND code > ? AND (? = '' OR code ILIKE ? ESCAPE '\\' OR name ILIKE ? ESCAPE '\\')
				ORDER BY code LIMIT ?""",
				MAPPER, tenantId, afterCode == null ? "" : afterCode, term, pattern, pattern, limit + 1);
		return Page.of(rows, limit, Warehouse::code);
	}

	@Transactional(readOnly = true)
	public Warehouse get(UUID id) {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("SELECT " + COLUMNS + " FROM warehouses WHERE tenant_id = ? AND id = ?", MAPPER, tenantId, id)
				.stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "WAREHOUSE_NOT_FOUND", "No such warehouse in this tenant"));
	}

	@Transactional
	public Warehouse create(NewWarehouse warehouse) {
		UUID tenantId = TenantContext.required().tenantId();
		UUID id;
		try {
			id = jdbc.queryForObject("INSERT INTO warehouses (tenant_id, code, name) VALUES (?, ?, ?) RETURNING id",
					UUID.class, tenantId, warehouse.code(), warehouse.name());
		} catch (DuplicateKeyException e) {
			throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_CODE", "A warehouse with this code already exists");
		}
		Warehouse created = get(id);
		auditLog.record("WAREHOUSE_CREATED", "WAREHOUSE", id.toString(), null,
				Map.of("code", created.code(), "name", created.name()));
		return created;
	}

	/** Optimistic update: zero rows match if someone else saved since the caller read {@code version}. */
	@Transactional
	public Warehouse update(UUID id, WarehouseChange change) {
		Warehouse before = get(id);
		int updated = jdbc.update("""
				UPDATE warehouses SET name = ?, version = version + 1, updated_at = now()
				WHERE tenant_id = ? AND id = ? AND version = ?""",
				change.name(), TenantContext.required().tenantId(), id, change.version());
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", "The warehouse was changed by someone else; reload and retry");
		}
		Warehouse after = get(id);
		auditLog.record("WAREHOUSE_UPDATED", "WAREHOUSE", id.toString(),
				Map.of("code", before.code(), "name", before.name()), Map.of("code", after.code(), "name", after.name()));
		return after;
	}
}
