package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import ledgerly.platform.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the real application against a real PostgreSQL (see db/bootstrap.sql). Isolation, roles
 * and audit are database behaviour, so they are verified against the database, not mocks.
 *
 * <p>Tests run at the same time (see junit-platform.properties). The few that change the MOA
 * tenant's roles or settings, or read its newest audit entry, hold {@link #MOA_STATE} so that
 * they still run one after another.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlatformIntegrationTest {
	static final UUID MOA = UUID.fromString("11111111-1111-4111-8111-111111111111");
	static final UUID NURI = UUID.fromString("22222222-2222-4222-8222-222222222222");
	static final String PASSWORD = "demo1234";
	static final String MOA_STATE = "moa-roles-settings-audit";

	@Value("${local.server.port}") int port;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate transactions;
	@Autowired JsonMapper json;
	final HttpClient http = HttpClient.newHttpClient();

	@AfterEach
	void clearScope() {
		TenantContext.clear();
	}

	// --- HTTP helpers -------------------------------------------------------------------------

	record Reply(int status, JsonNode body, HttpResponse<String> raw) {}

	Reply call(String method, String path, String cookie, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
				.header("Content-Type", "application/json");
		if (cookie != null) {
			request.header("Cookie", cookie);
		}
		HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		JsonNode parsed = response.body().isBlank() ? null : json.readTree(response.body());
		return new Reply(response.statusCode(), parsed, response);
	}

	String login(String email) throws Exception {
		Reply reply = call("POST", "/api/auth/login", null,
				"{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
		assertThat(reply.status()).isEqualTo(200);
		String setCookie = reply.raw().headers().firstValue("Set-Cookie").orElseThrow();
		assertThat(setCookie).contains("HttpOnly").contains("SameSite=Lax");
		return setCookie.substring(0, setCookie.indexOf(';'));
	}

	<T> T scoped(UUID tenantId, UUID userId, java.util.function.Supplier<T> work) {
		TenantContext.set(tenantId, userId);
		try {
			return transactions.execute(status -> work.get());
		} finally {
			TenantContext.clear();
		}
	}

	Integer countInTransaction(String table) {
		return transactions.execute(status -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class));
	}

	UUID userId(String cookie) throws Exception {
		return UUID.fromString(call("GET", "/api/auth/me", cookie, null).body().get("userId").asString());
	}

	// --- Authentication -----------------------------------------------------------------------

	@Test
	void healthIsPublicAndEverythingElseNeedsASession() throws Exception {
		assertThat(call("GET", "/health", null, null).status()).isEqualTo(200);
		Reply me = call("GET", "/api/auth/me", null, null);
		assertThat(me.status()).isEqualTo(401);
		assertThat(me.body().get("code").asString()).isEqualTo("UNAUTHENTICATED");
		assertThat(me.raw().headers().firstValue("X-Request-Id")).isPresent();
	}

	@Test
	void wrongPasswordAndUnknownEmailFailTheSameWay() throws Exception {
		Reply wrong = call("POST", "/api/auth/login", null, "{\"email\":\"admin@moa.example\",\"password\":\"nope\"}");
		Reply unknown = call("POST", "/api/auth/login", null, "{\"email\":\"ghost@moa.example\",\"password\":\"nope\"}");
		assertThat(wrong.status()).isEqualTo(401);
		assertThat(unknown.status()).isEqualTo(401);
		assertThat(wrong.body().get("code")).isEqualTo(unknown.body().get("code"));
		assertThat(wrong.body().get("message")).isEqualTo(unknown.body().get("message"));
	}

	@Test
	void loginBindsTheSessionToOneTenantAndLogoutEndsIt() throws Exception {
		String cookie = login("admin@moa.example");
		Reply me = call("GET", "/api/auth/me", cookie, null);
		assertThat(me.body().get("tenantId").asString()).isEqualTo(MOA.toString());
		assertThat(me.body().get("role").asString()).isEqualTo("ADMIN");
		assertThat(call("GET", "/api/tenant", cookie, null).body().get("slug").asString()).isEqualTo("moa-trade");

		assertThat(call("POST", "/api/auth/logout", cookie, null).status()).isEqualTo(204);
		assertThat(call("GET", "/api/auth/me", cookie, null).status()).isEqualTo(401);
	}

	// --- Tenant isolation ---------------------------------------------------------------------

	@Test
	void appRoleCannotBypassRowLevelSecurity() {
		Boolean privileged = jdbc.queryForObject(
				"SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user", Boolean.class);
		assertThat(privileged).isFalse();
		Integer ownedTables = jdbc.queryForObject(
				"SELECT count(*) FROM pg_tables WHERE schemaname = 'public' AND tableowner = current_user", Integer.class);
		assertThat(ownedTables).isZero();
	}

	@Test
	void withoutAScopeNoTenantDataIsVisible() {
		for (String table : List.of("tenants", "app_users", "memberships", "audit_log")) {
			assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
			assertThat(countInTransaction(table))
					.as(table + " in a transaction").isZero();
		}
	}

	@Test
	void aTenantScopeSeesOnlyItsOwnRows() throws Exception {
		UUID moaAdmin = userId(login("admin@moa.example"));
		scoped(MOA, moaAdmin, () -> {
			assertThat(jdbc.queryForList("SELECT id FROM tenants", UUID.class)).containsExactly(MOA);
			assertThat(jdbc.queryForList("SELECT DISTINCT tenant_id FROM memberships", UUID.class)).containsExactly(MOA);
			assertThat(jdbc.queryForList("SELECT email FROM app_users", String.class))
					.hasSize(4).allMatch(email -> email.endsWith("@moa.example"));
			// Asking for the other tenant by id returns nothing rather than an error.
			assertThat(jdbc.queryForList("SELECT id FROM tenants WHERE id = ?", UUID.class, NURI)).isEmpty();
			return null;
		});
	}

	@Test
	void writesCannotCrossTenants() throws Exception {
		UUID moaAdmin = userId(login("admin@moa.example"));
		int updated = scoped(MOA, moaAdmin, () -> jdbc.update("UPDATE tenants SET name = 'hijacked' WHERE id = ?", NURI));
		assertThat(updated).isZero();
		int roles = scoped(MOA, moaAdmin, () -> jdbc.update("UPDATE memberships SET role = 'ADMIN' WHERE tenant_id = ?", NURI));
		assertThat(roles).isZero();
		assertThatThrownBy(() -> scoped(MOA, moaAdmin, () -> jdbc.update("""
				INSERT INTO audit_log (tenant_id, actor_user_id, action, target_type, target_id)
				VALUES (?, ?, 'FORGED', 'TENANT', 'x')""", NURI, moaAdmin)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
	}

	@Test
	void aPooledConnectionDoesNotCarryTheScopeIntoTheNextTransaction() throws Exception {
		UUID moaAdmin = userId(login("admin@moa.example"));
		for (int i = 0; i < 30; i++) { // more rounds than pool connections, so connections are reused
			assertThat(scoped(MOA, moaAdmin, () -> jdbc.queryForObject("SELECT count(*) FROM tenants", Integer.class))).isEqualTo(1);
			assertThat(countInTransaction("tenants")).isZero();
			assertThat(jdbc.queryForObject("SELECT count(*) FROM tenants", Integer.class)).isZero();
		}
	}

	@Test
	void membersOfAnotherTenantNeverAppearThroughTheApi() throws Exception {
		Reply members = call("GET", "/api/members", login("admin@nuri.example"), null);
		assertThat(members.status()).isEqualTo(200);
		assertThat(members.body()).hasSize(4);
		members.body().forEach(member -> assertThat(member.get("email").asString()).endsWith("@nuri.example"));
	}

	// --- Roles and audit ----------------------------------------------------------------------

	@Test
	@ResourceLock(MOA_STATE)
	void rolesLimitWhatAUserMayDo() throws Exception {
		String sales = login("sales@moa.example");
		assertThat(call("GET", "/api/members", sales, null).status()).isEqualTo(403);
		assertThat(call("GET", "/api/audit", sales, null).status()).isEqualTo(403);
		assertThat(call("GET", "/api/tenant", sales, null).status()).isEqualTo(200);
		Reply put = call("PUT", "/api/tenant/settings", sales,
				"{\"name\":\"x\",\"taxRateBps\":0,\"orderApprovalLimit\":0,\"documentPrefix\":\"\",\"version\":0}");
		assertThat(put.status()).isEqualTo(403);
		assertThat(call("GET", "/api/audit", login("accounting@moa.example"), null).status()).isEqualTo(200);
	}

	@Test
	@ResourceLock(MOA_STATE)
	void aRoleChangeIsAuditedAndAppliesToSessionsAlreadyOpen() throws Exception {
		String admin = login("admin@moa.example");
		String accounting = login("accounting@moa.example");
		UUID accountingId = userId(accounting);
		assertThat(call("GET", "/api/audit", accounting, null).status()).isEqualTo(200);
		try {
			Reply change = call("PATCH", "/api/members/" + accountingId + "/role", admin, "{\"role\":\"SALES\"}");
			assertThat(change.status()).isEqualTo(200);
			String requestId = change.raw().headers().firstValue("X-Request-Id").orElseThrow();

			// The open session loses the permission on its very next request.
			assertThat(call("GET", "/api/audit", accounting, null).status()).isEqualTo(403);

			JsonNode entry = call("GET", "/api/audit?limit=1", admin, null).body().get(0);
			assertThat(entry.get("action").asString()).isEqualTo("MEMBER_ROLE_CHANGED");
			assertThat(entry.get("targetId").asString()).isEqualTo(accountingId.toString());
			assertThat(entry.get("beforeState").asString()).contains("ACCOUNTING");
			assertThat(entry.get("afterState").asString()).contains("SALES");
			assertThat(entry.get("requestId").asString()).isEqualTo(requestId);
		} finally {
			call("PATCH", "/api/members/" + accountingId + "/role", admin, "{\"role\":\"ACCOUNTING\"}");
		}
	}

	@Test
	void theLastAdminCannotBeDemotedAndOtherTenantsMembersAreNotFound() throws Exception {
		String admin = login("admin@moa.example");
		Reply demote = call("PATCH", "/api/members/" + userId(admin) + "/role", admin, "{\"role\":\"SALES\"}");
		assertThat(demote.status()).isEqualTo(409);
		assertThat(demote.body().get("code").asString()).isEqualTo("LAST_ADMIN");

		UUID nuriSales = userId(login("sales@nuri.example"));
		Reply foreign = call("PATCH", "/api/members/" + nuriSales + "/role", admin, "{\"role\":\"ADMIN\"}");
		assertThat(foreign.status()).isEqualTo(404);
	}

	@Test
	@ResourceLock(MOA_STATE)
	void settingsUseOptimisticVersionsAndEveryChangeIsAudited() throws Exception {
		String admin = login("admin@moa.example");
		JsonNode before = call("GET", "/api/tenant", admin, null).body();
		int version = before.get("version").asInt();
		String template = "{\"name\":\"%s\",\"taxRateBps\":%d,\"orderApprovalLimit\":%d,\"documentPrefix\":\"MOA\",\"version\":%d}";
		try {
			Reply saved = call("PUT", "/api/tenant/settings", admin, template.formatted("모아유통", 1000, 7000000L, version));
			assertThat(saved.status()).isEqualTo(200);
			assertThat(saved.body().get("version").asInt()).isEqualTo(version + 1);
			assertThat(saved.body().get("orderApprovalLimit").asLong()).isEqualTo(7000000L);

			// A second editor who still holds the old version is refused, not silently overwritten.
			Reply stale = call("PUT", "/api/tenant/settings", admin, template.formatted("모아유통", 1000, 1L, version));
			assertThat(stale.status()).isEqualTo(409);
			assertThat(stale.body().get("code").asString()).isEqualTo("STALE_VERSION");
			assertThat(call("GET", "/api/tenant", admin, null).body().get("orderApprovalLimit").asLong()).isEqualTo(7000000L);

			JsonNode entry = call("GET", "/api/audit?limit=1", admin, null).body().get(0);
			assertThat(entry.get("action").asString()).isEqualTo("TENANT_SETTINGS_CHANGED");
			assertThat(entry.get("afterState").asString()).contains("7000000");
		} finally {
			int current = call("GET", "/api/tenant", admin, null).body().get("version").asInt();
			call("PUT", "/api/tenant/settings", admin, template.formatted("모아유통", 1000, 5000000L, current));
		}
		assertThat(call("PUT", "/api/tenant/settings", admin, "{\"name\":\"\",\"taxRateBps\":-1}").status()).isEqualTo(400);
	}

	@Test
	void theAuditLogCannotBeRewrittenByTheApplication() throws Exception {
		UUID moaAdmin = userId(login("admin@moa.example"));
		assertThatThrownBy(() -> scoped(MOA, moaAdmin, () -> jdbc.update("UPDATE audit_log SET action = 'x'")))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
		assertThatThrownBy(() -> scoped(MOA, moaAdmin, () -> jdbc.update("DELETE FROM audit_log")))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
	}
}
