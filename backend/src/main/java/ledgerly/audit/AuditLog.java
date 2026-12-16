package ledgerly.audit;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Append-only record of who changed what. Writing requires an existing transaction, so an audit row
 * commits or rolls back together with the change it describes.
 */
@Service
public class AuditLog {
	public record Entry(long id, UUID actorUserId, String action, String targetType, String targetId,
			String beforeState, String afterState, String requestId, Instant createdAt) {}

	private static final String COLUMNS =
			"id, actor_user_id, action, target_type, target_id, before_state::text, after_state::text, request_id, created_at";
	private static final RowMapper<Entry> MAPPER = (rs, i) -> new Entry(rs.getLong("id"),
			rs.getObject("actor_user_id", UUID.class), rs.getString("action"), rs.getString("target_type"),
			rs.getString("target_id"), rs.getString("before_state"), rs.getString("after_state"),
			rs.getString("request_id"), rs.getTimestamp("created_at").toInstant());

	private final JdbcTemplate jdbc;
	private final JsonMapper json;

	AuditLog(JdbcTemplate jdbc, JsonMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void record(String action, String targetType, String targetId, Map<String, ?> before, Map<String, ?> after) {
		TenantContext.Scope scope = TenantContext.required();
		jdbc.update("""
				INSERT INTO audit_log (tenant_id, actor_user_id, action, target_type, target_id, before_state, after_state, request_id)
				VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)""",
				scope.tenantId(), scope.userId(), action, targetType, targetId,
				before == null ? null : json.writeValueAsString(before),
				after == null ? null : json.writeValueAsString(after), RequestIdFilter.current());
	}

	/** Everything recorded about one target, oldest first. */
	@Transactional(readOnly = true)
	public List<Entry> history(String targetType, String targetId) {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("SELECT " + COLUMNS
				+ " FROM audit_log WHERE tenant_id = ? AND target_type = ? AND target_id = ? ORDER BY id LIMIT 1000",
				MAPPER, tenantId, targetType, targetId);
	}

	@Transactional(readOnly = true)
	public List<Entry> recent(Long beforeId, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("SELECT " + COLUMNS + " FROM audit_log WHERE tenant_id = ? AND id < ? ORDER BY id DESC LIMIT ?",
				MAPPER, tenantId, beforeId == null ? Long.MAX_VALUE : beforeId, limit);
	}
}
