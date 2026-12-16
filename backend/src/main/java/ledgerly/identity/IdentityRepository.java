package ledgerly.identity;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class IdentityRepository {
	record Credentials(UUID userId, String passwordHash) {}

	record TenantChoice(UUID tenantId, String slug, String name, Role role) {}

	record Member(UUID userId, String email, String displayName, Role role) {}

	private final JdbcTemplate jdbc;

	IdentityRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	Optional<Credentials> findCredentials(String email) {
		return jdbc.query("SELECT id, password_hash FROM auth_find_user(?)",
				(rs, i) -> new Credentials(rs.getObject("id", UUID.class), rs.getString("password_hash")), email)
				.stream().findFirst();
	}

	/** Relies on the scope's user id: RLS shows a user their own memberships. */
	List<TenantChoice> tenantsOf(UUID userId) {
		return jdbc.query("""
				SELECT t.id, t.slug, t.name, m.role
				FROM memberships m JOIN tenants t ON t.id = m.tenant_id
				WHERE m.user_id = ? ORDER BY t.slug""",
				(rs, i) -> new TenantChoice(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getString("name"),
						Role.valueOf(rs.getString("role"))), userId);
	}

	Optional<CurrentUser> findCurrentUser(UUID userId, UUID tenantId) {
		return jdbc.query("""
				SELECT u.email, u.display_name, m.role
				FROM memberships m JOIN app_users u ON u.id = m.user_id
				WHERE m.user_id = ? AND m.tenant_id = ?""",
				(rs, i) -> new CurrentUser(userId, tenantId, rs.getString("email"), rs.getString("display_name"),
						Role.valueOf(rs.getString("role"))), userId, tenantId)
				.stream().findFirst();
	}

	List<Member> members(UUID tenantId) {
		return jdbc.query("""
				SELECT u.id, u.email, u.display_name, m.role
				FROM memberships m JOIN app_users u ON u.id = m.user_id
				WHERE m.tenant_id = ? ORDER BY u.email""",
				(rs, i) -> new Member(rs.getObject("id", UUID.class), rs.getString("email"), rs.getString("display_name"),
						Role.valueOf(rs.getString("role"))), tenantId);
	}

	/** Locks every membership row of the tenant so concurrent role changes run one at a time. */
	List<Member> lockMembers(UUID tenantId) {
		jdbc.query("SELECT user_id FROM memberships WHERE tenant_id = ? ORDER BY user_id FOR UPDATE",
				(rs, i) -> rs.getObject(1, UUID.class), tenantId);
		return members(tenantId);
	}

	int updateRole(UUID tenantId, UUID userId, Role expected, Role next) {
		return jdbc.update("UPDATE memberships SET role = ? WHERE tenant_id = ? AND user_id = ? AND role = ?",
				next.name(), tenantId, userId, expected.name());
	}
}
