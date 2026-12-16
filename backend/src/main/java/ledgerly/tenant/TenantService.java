package ledgerly.tenant;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.platform.ApiException;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TenantService {
	public record Tenant(UUID id, String slug, String name, String plan, String currency, int taxRateBps,
			long orderApprovalLimit, String documentPrefix, int version) {}

	public record SettingsChange(String name, int taxRateBps, long orderApprovalLimit, String documentPrefix, int version) {}

	private final JdbcTemplate jdbc;
	private final AuditLog auditLog;

	TenantService(JdbcTemplate jdbc, AuditLog auditLog) {
		this.jdbc = jdbc;
		this.auditLog = auditLog;
	}

	@Transactional(readOnly = true)
	public Tenant current() {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("""
				SELECT id, slug, name, plan, currency, tax_rate_bps, order_approval_limit, document_prefix, version
				FROM tenants WHERE id = ?""",
				(rs, i) -> new Tenant(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getString("name"),
						rs.getString("plan"), rs.getString("currency"), rs.getInt("tax_rate_bps"),
						rs.getLong("order_approval_limit"), rs.getString("document_prefix"), rs.getInt("version")),
				tenantId).stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "Tenant not found"));
	}

	/**
	 * Optimistic update: the caller sends the version it read. If someone else saved in between, zero
	 * rows match and the caller is told to reload instead of silently overwriting.
	 */
	@Transactional
	public Tenant updateSettings(SettingsChange change) {
		Tenant before = current();
		int updated = jdbc.update("""
				UPDATE tenants SET name = ?, tax_rate_bps = ?, order_approval_limit = ?, document_prefix = ?,
				       version = version + 1, updated_at = now()
				WHERE id = ? AND version = ?""",
				change.name(), change.taxRateBps(), change.orderApprovalLimit(), change.documentPrefix(),
				before.id(), change.version());
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", "Settings were changed by someone else; reload and retry");
		}
		Tenant after = current();
		auditLog.record("TENANT_SETTINGS_CHANGED", "TENANT", before.id().toString(), settings(before), settings(after));
		return after;
	}

	private static Map<String, Object> settings(Tenant t) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("name", t.name());
		map.put("taxRateBps", t.taxRateBps());
		map.put("orderApprovalLimit", t.orderApprovalLimit());
		map.put("documentPrefix", t.documentPrefix());
		return map;
	}
}
