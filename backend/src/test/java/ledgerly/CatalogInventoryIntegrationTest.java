package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import ledgerly.inventory.InventoryService;
import ledgerly.platform.ApiException;
import ledgerly.platform.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Master data and the stock ledger against a real PostgreSQL. The stock rules are about what the
 * database does when requests race, so the races are run for real: many threads, one row.
 *
 * <p>Shares the Spring context of {@link PlatformIntegrationTest}. Each test creates the items and
 * warehouses it needs under random codes, so the suite can be run again on the same database and
 * the tests can run at the same time (see junit-platform.properties): no test looks at a row that
 * another one writes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CatalogInventoryIntegrationTest {
	static final UUID MOA = UUID.fromString("11111111-1111-4111-8111-111111111111");
	static final UUID NURI = UUID.fromString("22222222-2222-4222-8222-222222222222");
	/** The tenant these tests write to. PlatformIntegrationTest changes MOA, so the two classes can run side by side. */
	static final UUID HOME = NURI;
	static final UUID OTHER = MOA;
	static final String ADMIN = "admin@nuri.example";
	static final String OTHER_ADMIN = "admin@moa.example";
	static final String PASSWORD = "demo1234";
	static final int RACERS = 20;
	/** One login per account for the whole class; sessions live in the database. */
	static final Map<String, String> COOKIES = new ConcurrentHashMap<>();
	static final Map<String, UUID> USER_IDS = new ConcurrentHashMap<>();

	@Value("${local.server.port}") int port;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate transactions;
	@Autowired JsonMapper json;
	@Autowired InventoryService inventory;
	final HttpClient http = HttpClient.newHttpClient();

	@AfterEach
	void clearScope() {
		TenantContext.clear();
	}

	// --- Helpers ------------------------------------------------------------------------------

	record Reply(int status, JsonNode body, HttpResponse<String> raw) {
		String code() {
			return body.get("code").asString();
		}
	}

	record Stock(UUID itemId, UUID warehouseId) {}

	Reply call(String method, String path, String cookie, String body, String... headers) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
				.header("Content-Type", "application/json");
		if (cookie != null) {
			request.header("Cookie", cookie);
		}
		for (int i = 0; i < headers.length; i += 2) {
			request.header(headers[i], headers[i + 1]);
		}
		HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		JsonNode parsed = response.body().isBlank() ? null : json.readTree(response.body());
		return new Reply(response.statusCode(), parsed, response);
	}

	String login(String email) {
		return COOKIES.computeIfAbsent(email, e -> {
			try {
				Reply reply = call("POST", "/api/auth/login", null, "{\"email\":\"" + e + "\",\"password\":\"" + PASSWORD + "\"}");
				assertThat(reply.status()).isEqualTo(200);
				USER_IDS.put(e, UUID.fromString(reply.body().get("userId").asString()));
				String setCookie = reply.raw().headers().firstValue("Set-Cookie").orElseThrow();
				return setCookie.substring(0, setCookie.indexOf(';'));
			} catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		});
	}

	UUID userId(String email) {
		login(email);
		return USER_IDS.get(email);
	}

	<T> T scoped(UUID tenantId, UUID userId, Supplier<T> work) {
		TenantContext.set(tenantId, userId);
		try {
			return transactions.execute(status -> work.get());
		} finally {
			TenantContext.clear();
		}
	}

	<T> T asAdmin(Supplier<T> work) {
		return scoped(HOME, userId(ADMIN), work);
	}

	/** The newest audit entry about one target; other tests write to the same log at the same time. */
	JsonNode latestAudit(String cookie, String targetId) throws Exception {
		for (JsonNode entry : call("GET", "/api/audit?limit=200", cookie, null).body()) {
			if (entry.get("targetId").asString().equals(targetId)) {
				return entry;
			}
		}
		throw new AssertionError("no audit entry for " + targetId);
	}

	static String unique(String prefix) {
		return prefix + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
	}

	UUID createItem(String cookie, String sku) throws Exception {
		Reply reply = call("POST", "/api/items", cookie,
				"{\"sku\":\"" + sku + "\",\"name\":\"Test item\",\"unit\":\"EA\",\"unitPrice\":1000}");
		assertThat(reply.status()).isEqualTo(201);
		return UUID.fromString(reply.body().get("id").asString());
	}

	UUID createWarehouse(String cookie) throws Exception {
		Reply reply = call("POST", "/api/warehouses", cookie, "{\"code\":\"" + unique("TW") + "\",\"name\":\"Test warehouse\"}");
		assertThat(reply.status()).isEqualTo(201);
		return UUID.fromString(reply.body().get("id").asString());
	}

	/** A fresh item in a fresh warehouse of the home tenant, with no stock yet. */
	Stock newStock() throws Exception {
		String admin = login(ADMIN);
		return new Stock(createItem(admin, unique("TI")), createWarehouse(admin));
	}

	static String movementBody(Stock stock, long quantity, String reason) {
		return "{\"itemId\":\"" + stock.itemId() + "\",\"warehouseId\":\"" + stock.warehouseId() + "\",\"quantity\":" + quantity
				+ (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}";
	}

	Reply receipt(String cookie, Stock stock, long quantity, UUID key) throws Exception {
		return call("POST", "/api/inventory/receipts", cookie, movementBody(stock, quantity, null), "Idempotency-Key", key.toString());
	}

	Reply adjustment(String cookie, Stock stock, long quantity, UUID key) throws Exception {
		return call("POST", "/api/inventory/adjustments", cookie, movementBody(stock, quantity, "stock count"),
				"Idempotency-Key", key.toString());
	}

	record Figures(long onHand, long reserved) {}

	/** The balance row as the tenant sees it; (0, 0) if no stock has ever moved. */
	Figures balance(Stock stock) {
		return asAdmin(() -> jdbc.query("SELECT on_hand, reserved FROM stock_balances WHERE item_id = ? AND warehouse_id = ?",
				(rs, i) -> new Figures(rs.getLong(1), rs.getLong(2)), stock.itemId(), stock.warehouseId())
				.stream().findFirst().orElse(new Figures(0, 0)));
	}

	/** What the ledger alone says the balance should be. */
	Figures ledger(Stock stock) {
		return asAdmin(() -> jdbc.queryForObject("""
				SELECT coalesce(sum(quantity) FILTER (WHERE type IN ('RECEIPT', 'ADJUSTMENT')), 0)::bigint,
				       coalesce(sum(CASE type WHEN 'RESERVE' THEN quantity WHEN 'RELEASE' THEN -quantity ELSE 0 END), 0)::bigint
				FROM stock_movements WHERE item_id = ? AND warehouse_id = ?""",
				(rs, i) -> new Figures(rs.getLong(1), rs.getLong(2)), stock.itemId(), stock.warehouseId()));
	}

	int movements(Stock stock, String type) {
		return asAdmin(() -> jdbc.queryForObject(
				"SELECT count(*) FROM stock_movements WHERE item_id = ? AND warehouse_id = ? AND (?::text IS NULL OR type = ?)",
				Integer.class, stock.itemId(), stock.warehouseId(), type, type));
	}

	/** Runs the task on {@code count} threads that are all released at the same instant. */
	<T> List<T> race(int count, IntFunction<T> task) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(count);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<T>> futures = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				int n = i;
				Callable<T> job = () -> {
					start.await();
					return task.apply(n);
				};
				futures.add(pool.submit(job));
			}
			start.countDown();
			List<T> results = new ArrayList<>();
			for (Future<T> future : futures) {
				results.add(future.get(120, TimeUnit.SECONDS));
			}
			return results;
		} finally {
			pool.shutdownNow();
		}
	}

	// --- Stock under concurrency --------------------------------------------------------------

	@Test
	void whenManyReserveTheLastUnitExactlyOneWins() throws Exception {
		Stock stock = newStock();
		UUID admin = userId(ADMIN);
		assertThat(receipt(login(ADMIN), stock, 1, UUID.randomUUID()).status()).isEqualTo(201);

		List<String> outcomes = race(RACERS, n -> {
			TenantContext.set(HOME, admin);
			try {
				inventory.reserve(stock.itemId(), stock.warehouseId(), 1, "TEST", "racer-" + n, UUID.randomUUID());
				return "RESERVED";
			} catch (ApiException e) {
				return e.code();
			} finally {
				TenantContext.clear();
			}
		});

		assertThat(outcomes).filteredOn("RESERVED"::equals).hasSize(1);
		assertThat(outcomes).filteredOn("INSUFFICIENT_STOCK"::equals).hasSize(RACERS - 1);
		assertThat(balance(stock)).isEqualTo(new Figures(1, 1));
		assertThat(movements(stock, "RESERVE")).isEqualTo(1);
		assertThat(ledger(stock)).isEqualTo(balance(stock));
	}

	@Test
	void concurrentReceiptsWithTheSameKeyMoveStockOnce() throws Exception {
		Stock stock = newStock();
		String admin = login(ADMIN);
		UUID key = UUID.randomUUID();

		List<Reply> replies = race(RACERS, n -> {
			try {
				return receipt(admin, stock, 7, key);
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});

		assertThat(replies).filteredOn(r -> r.status() == 201).hasSize(1);
		assertThat(replies).filteredOn(r -> r.status() == 200).hasSize(RACERS - 1);
		assertThat(replies.stream().map(r -> r.body().get("id").asLong()).distinct()).hasSize(1);
		assertThat(balance(stock)).isEqualTo(new Figures(7, 0));
		assertThat(movements(stock, null)).isEqualTo(1);
	}

	@Test
	void concurrentReceiptsWithDifferentKeysAreAllCounted() throws Exception {
		Stock stock = newStock();
		String admin = login(ADMIN);

		List<Reply> replies = race(RACERS, n -> {
			try {
				return receipt(admin, stock, n + 1, UUID.randomUUID());
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});

		assertThat(replies).allMatch(r -> r.status() == 201);
		long expected = RACERS * (RACERS + 1) / 2; // 1 + 2 + ... + 20: no update was lost
		assertThat(balance(stock)).isEqualTo(new Figures(expected, 0));
		assertThat(movements(stock, "RECEIPT")).isEqualTo(RACERS);
		assertThat(ledger(stock)).isEqualTo(balance(stock));
		// Each ledger row recorded a different running total, so the writes really ran one at a time.
		assertThat(replies.stream().map(r -> r.body().get("onHandAfter").asLong()).distinct()).hasSize(RACERS);
	}

	// --- Ledger and balance -------------------------------------------------------------------

	@Test
	void theLedgerExplainsTheBalanceAfterEveryKindOfMovement() throws Exception {
		Stock stock = newStock();
		String admin = login(ADMIN);
		assertThat(receipt(admin, stock, 10, UUID.randomUUID()).status()).isEqualTo(201);
		assertThat(adjustment(admin, stock, -3, UUID.randomUUID()).status()).isEqualTo(201);
		asAdmin(() -> inventory.reserve(stock.itemId(), stock.warehouseId(), 4, "TEST", "order-1", UUID.randomUUID()));
		InventoryService.Result released =
				asAdmin(() -> inventory.release(stock.itemId(), stock.warehouseId(), 1, "TEST", "order-1", UUID.randomUUID()));

		assertThat(balance(stock)).isEqualTo(new Figures(7, 3));
		assertThat(ledger(stock)).isEqualTo(balance(stock));
		assertThat(released.movement().onHandAfter()).isEqualTo(7);
		assertThat(released.movement().reservedAfter()).isEqualTo(3);

		assertThatThrownBy(() -> asAdmin(() ->
				inventory.release(stock.itemId(), stock.warehouseId(), 4, "TEST", "order-1", UUID.randomUUID())))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INSUFFICIENT_RESERVATION"));
		assertThat(balance(stock)).isEqualTo(new Figures(7, 3));

		// The same figures through the API, newest movement first, two per page.
		JsonNode row = call("GET", "/api/inventory/balances?itemId=" + stock.itemId(), admin, null).body().get("items").get(0);
		assertThat(row.get("onHand").asLong()).isEqualTo(7);
		assertThat(row.get("reserved").asLong()).isEqualTo(3);
		assertThat(row.get("available").asLong()).isEqualTo(4);
		JsonNode first = call("GET", "/api/inventory/movements?limit=2&itemId=" + stock.itemId(), admin, null).body();
		assertThat(first.get("items")).hasSize(2);
		assertThat(first.get("items").get(0).get("type").asString()).isEqualTo("RELEASE");
		assertThat(first.get("items").get(1).get("type").asString()).isEqualTo("RESERVE");
		JsonNode second = call("GET", "/api/inventory/movements?limit=2&itemId=" + stock.itemId() + "&before="
				+ first.get("nextCursor").asString(), admin, null).body();
		assertThat(second.get("items")).hasSize(2);
		assertThat(second.get("items").get(0).get("type").asString()).isEqualTo("ADJUSTMENT");
		assertThat(second.get("items").get(0).get("quantity").asLong()).isEqualTo(-3);
		assertThat(second.get("nextCursor").isNull()).isTrue();
	}

	@Test
	void everyBalanceOfATenantEqualsTheSumOfItsLedger() {
		for (String email : List.of("admin@moa.example", "admin@nuri.example")) {
			UUID tenantId = email.contains("moa") ? MOA : NURI;
			Integer mismatches = scoped(tenantId, userId(email), () -> jdbc.queryForObject("""
					SELECT count(*)
					FROM stock_balances b
					FULL JOIN (
					    SELECT item_id, warehouse_id,
					           coalesce(sum(CASE WHEN type IN ('RECEIPT', 'ADJUSTMENT', 'RETURN') THEN quantity
					                             WHEN type = 'SHIPMENT' THEN -quantity ELSE 0 END), 0) AS on_hand,
					           coalesce(sum(CASE type WHEN 'RESERVE' THEN quantity WHEN 'RELEASE' THEN -quantity
					                             WHEN 'SHIPMENT' THEN -quantity ELSE 0 END), 0) AS reserved
					    FROM stock_movements GROUP BY item_id, warehouse_id
					) l USING (item_id, warehouse_id)
					WHERE coalesce(b.on_hand, 0) <> coalesce(l.on_hand, 0) OR coalesce(b.reserved, 0) <> coalesce(l.reserved, 0)""",
					Integer.class));
			assertThat(mismatches).as(email).isZero();
		}
	}

	@Test
	void stockNeverGoesBelowZeroOrBelowWhatIsReserved() throws Exception {
		Stock stock = newStock();
		String admin = login(ADMIN);
		assertThat(receipt(admin, stock, 5, UUID.randomUUID()).status()).isEqualTo(201);

		Reply belowZero = adjustment(admin, stock, -6, UUID.randomUUID());
		assertThat(belowZero.status()).isEqualTo(409);
		assertThat(belowZero.code()).isEqualTo("INSUFFICIENT_STOCK");

		asAdmin(() -> inventory.reserve(stock.itemId(), stock.warehouseId(), 3, "TEST", "order-2", UUID.randomUUID()));
		Reply belowReserved = adjustment(admin, stock, -3, UUID.randomUUID()); // 5 - 3 = 2 on hand, but 3 are promised
		assertThat(belowReserved.status()).isEqualTo(409);
		assertThat(belowReserved.code()).isEqualTo("INSUFFICIENT_STOCK");

		// Nothing was written by either refusal: one receipt and one reservation, nothing else.
		assertThat(balance(stock)).isEqualTo(new Figures(5, 3));
		assertThat(movements(stock, null)).isEqualTo(2);

		assertThat(adjustment(admin, stock, -2, UUID.randomUUID()).status()).isEqualTo(201);
		assertThat(balance(stock)).isEqualTo(new Figures(3, 3));
		assertThat(ledger(stock)).isEqualTo(balance(stock));

		// A refusal on a pair that never had stock leaves no balance row behind either.
		Stock empty = newStock();
		assertThat(adjustment(admin, empty, -1, UUID.randomUUID()).status()).isEqualTo(409);
		assertThat(asAdmin(() -> jdbc.queryForObject(
				"SELECT count(*) FROM stock_balances WHERE item_id = ?", Integer.class, empty.itemId()))).isZero();
	}

	// --- Idempotency --------------------------------------------------------------------------

	@Test
	void anIdempotencyKeyBelongsToOneRequest() throws Exception {
		Stock stock = newStock();
		String admin = login(ADMIN);
		UUID key = UUID.randomUUID();
		Reply first = receipt(admin, stock, 5, key);
		assertThat(first.status()).isEqualTo(201);

		Reply retry = receipt(admin, stock, 5, key);
		assertThat(retry.status()).isEqualTo(200);
		assertThat(retry.body().get("id").asLong()).isEqualTo(first.body().get("id").asLong());

		Reply otherQuantity = receipt(admin, stock, 6, key);
		assertThat(otherQuantity.status()).isEqualTo(409);
		assertThat(otherQuantity.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
		Reply otherOperation = adjustment(admin, stock, 5, key);
		assertThat(otherOperation.status()).isEqualTo(409);
		assertThat(otherOperation.code()).isEqualTo("IDEMPOTENCY_CONFLICT");

		assertThat(balance(stock)).isEqualTo(new Figures(5, 0));
		assertThat(movements(stock, null)).isEqualTo(1);

		// A refused attempt records nothing, so its key is still free for the corrected request.
		UUID second = UUID.randomUUID();
		assertThat(adjustment(admin, stock, -100, second).status()).isEqualTo(409);
		assertThat(adjustment(admin, stock, -1, second).status()).isEqualTo(201);
		assertThat(balance(stock)).isEqualTo(new Figures(4, 0));

		String body = movementBody(stock, 1, null);
		Reply missing = call("POST", "/api/inventory/receipts", admin, body);
		assertThat(missing.status()).isEqualTo(400);
		assertThat(missing.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
		assertThat(call("POST", "/api/inventory/receipts", admin, body, "Idempotency-Key", "not-a-uuid").status()).isEqualTo(400);
		assertThat(call("POST", "/api/inventory/adjustments", admin, movementBody(stock, 1, null), "Idempotency-Key",
				UUID.randomUUID().toString()).status()).as("adjustment without a reason").isEqualTo(400);
		assertThat(balance(stock)).isEqualTo(new Figures(4, 0));
	}

	// --- Tenant isolation ---------------------------------------------------------------------

	@Test
	void withoutAScopeNoCatalogOrStockRowIsVisible() {
		for (String table : List.of("customers", "items", "warehouses", "stock_balances", "stock_movements")) {
			assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
			Integer inTransaction = transactions.execute(status -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class));
			assertThat(inTransaction).as(table + " in a transaction").isZero();
		}
	}

	@Test
	void stockAndCatalogCannotCrossTenants() throws Exception {
		Stock home = newStock();
		String homeAdmin = login(ADMIN);
		assertThat(receipt(homeAdmin, home, 9, UUID.randomUUID()).status()).isEqualTo(201);

		String otherAdmin = login(OTHER_ADMIN);
		UUID otherAdminId = userId(OTHER_ADMIN);
		Stock other = scoped(OTHER, otherAdminId, () -> new Stock(
				jdbc.queryForObject("SELECT id FROM items WHERE sku = 'BEV-001'", UUID.class),
				jdbc.queryForObject("SELECT id FROM warehouses WHERE code = 'WH-MAIN'", UUID.class)));

		// The other tenant's rows are simply not there.
		assertThat(call("GET", "/api/items/" + home.itemId(), otherAdmin, null).status()).isEqualTo(404);
		assertThat(call("GET", "/api/warehouses/" + home.warehouseId(), otherAdmin, null).status()).isEqualTo(404);
		assertThat(call("GET", "/api/inventory/balances?itemId=" + home.itemId(), otherAdmin, null).body().get("items")).isEmpty();
		assertThat(call("GET", "/api/inventory/movements?itemId=" + home.itemId(), otherAdmin, null).body().get("items")).isEmpty();

		Reply foreignItem = receipt(otherAdmin, home, 1, UUID.randomUUID());
		assertThat(foreignItem.status()).isEqualTo(404);
		assertThat(foreignItem.code()).isEqualTo("ITEM_NOT_FOUND");
		Reply foreignWarehouse = receipt(otherAdmin, new Stock(other.itemId(), home.warehouseId()), 1, UUID.randomUUID());
		assertThat(foreignWarehouse.status()).isEqualTo(404);
		assertThat(foreignWarehouse.code()).isEqualTo("WAREHOUSE_NOT_FOUND");
		assertThat(balance(home)).isEqualTo(new Figures(9, 0));

		// Even SQL written by hand inside tenant A cannot attach a movement to tenant B's item ...
		String insert = """
				INSERT INTO stock_movements (tenant_id, item_id, warehouse_id, type, quantity, on_hand_after, reserved_after,
				    idempotency_key, request_hash, actor_user_id)
				VALUES (?, ?, ?, 'RECEIPT', 1, 1, 0, gen_random_uuid(), 'forged', ?)""";
		UUID homeAdminId = userId(ADMIN);
		assertThatThrownBy(() -> asAdmin(() -> jdbc.update(insert, HOME, other.itemId(), home.warehouseId(), homeAdminId)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("foreign key");
		assertThatThrownBy(() -> asAdmin(() -> jdbc.update(
				"INSERT INTO stock_balances (tenant_id, item_id, warehouse_id) VALUES (?, ?, ?)", HOME, other.itemId(), home.warehouseId())))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("foreign key");
		// ... nor write a row under tenant B's id.
		assertThatThrownBy(() -> asAdmin(() -> jdbc.update(insert, OTHER, other.itemId(), other.warehouseId(), homeAdminId)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		int renamed = asAdmin(() -> jdbc.update("UPDATE items SET name = 'hijacked' WHERE id = ?", other.itemId()));
		assertThat(renamed).isZero();
	}

	@Test
	void theStockLedgerCannotBeRewrittenByTheApplication() throws Exception {
		Stock stock = newStock();
		assertThat(receipt(login(ADMIN), stock, 2, UUID.randomUUID()).status()).isEqualTo(201);
		for (String statement : List.of(
				"UPDATE stock_movements SET quantity = 99",
				"DELETE FROM stock_movements",
				"DELETE FROM stock_balances",
				"DELETE FROM items",
				"UPDATE items SET sku = 'RENAMED'")) {
			assertThatThrownBy(() -> asAdmin(() -> jdbc.update(statement))).as(statement)
					.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
		}
		assertThat(balance(stock)).isEqualTo(new Figures(2, 0));
	}

	// --- Catalog: roles, audit, versions, paging ----------------------------------------------

	@Test
	void rolesDecideWhoMayChangeCatalogAndStock() throws Exception {
		Stock stock = newStock();
		String sales = login("sales@nuri.example");
		String warehouse = login("warehouse@nuri.example");
		String accounting = login("accounting@nuri.example");
		String customer = "{\"code\":\"" + unique("TC") + "\",\"name\":\"Role test\",\"creditLimit\":1000}";

		// Sales manages master data but may not touch stock.
		Reply created = call("POST", "/api/customers", sales, customer);
		assertThat(created.status()).isEqualTo(201);
		assertThat(receipt(sales, stock, 1, UUID.randomUUID()).status()).isEqualTo(403);
		assertThat(adjustment(sales, stock, 1, UUID.randomUUID()).status()).isEqualTo(403);
		assertThat(call("GET", "/api/inventory/balances", sales, null).status()).isEqualTo(200);

		// Warehouse staff move stock but may not edit master data.
		assertThat(receipt(warehouse, stock, 1, UUID.randomUUID()).status()).isEqualTo(201);
		assertThat(call("POST", "/api/customers", warehouse,
				"{\"code\":\"" + unique("TC") + "\",\"name\":\"Denied\",\"creditLimit\":0}").status()).isEqualTo(403);
		assertThat(call("PUT", "/api/customers/" + created.body().get("id").asString(), warehouse,
				"{\"name\":\"Denied\",\"creditLimit\":0,\"status\":\"ACTIVE\",\"version\":0}").status()).isEqualTo(403);
		assertThat(call("GET", "/api/customers?limit=1", warehouse, null).status()).isEqualTo(200);

		// Accounting reads everything here and changes nothing.
		assertThat(call("GET", "/api/items?limit=1", accounting, null).status()).isEqualTo(200);
		assertThat(call("POST", "/api/items", accounting,
				"{\"sku\":\"" + unique("TI") + "\",\"name\":\"Denied\",\"unit\":\"EA\",\"unitPrice\":0}").status()).isEqualTo(403);
		assertThat(receipt(accounting, stock, 1, UUID.randomUUID()).status()).isEqualTo(403);
		assertThat(balance(stock)).isEqualTo(new Figures(1, 0));
	}

	@Test
	void catalogChangesAreAuditedAndUseOptimisticVersions() throws Exception {
		String admin = login(ADMIN);
		String code = unique("TC");
		Reply created = call("POST", "/api/customers", admin, "{\"code\":\"" + code + "\",\"name\":\"Audit test\",\"creditLimit\":1000}");
		assertThat(created.status()).isEqualTo(201);
		String id = created.body().get("id").asString();
		JsonNode creation = latestAudit(admin, id);
		assertThat(creation.get("action").asString()).isEqualTo("CUSTOMER_CREATED");
		assertThat(creation.get("targetId").asString()).isEqualTo(id);
		assertThat(creation.get("beforeState").isNull()).isTrue();
		assertThat(creation.get("afterState").asString()).contains(code);

		Reply duplicate = call("POST", "/api/customers", admin, "{\"code\":\"" + code + "\",\"name\":\"Again\",\"creditLimit\":0}");
		assertThat(duplicate.status()).isEqualTo(409);
		assertThat(duplicate.code()).isEqualTo("DUPLICATE_CODE");

		String update = "{\"name\":\"Audit test\",\"creditLimit\":%d,\"status\":\"%s\",\"version\":%d}";
		Reply saved = call("PUT", "/api/customers/" + id, admin, update.formatted(2500, "INACTIVE", 0));
		assertThat(saved.status()).isEqualTo(200);
		assertThat(saved.body().get("version").asInt()).isEqualTo(1);
		String requestId = saved.raw().headers().firstValue("X-Request-Id").orElseThrow();
		JsonNode change = latestAudit(admin, id);
		assertThat(change.get("action").asString()).isEqualTo("CUSTOMER_UPDATED");
		assertThat(change.get("targetId").asString()).isEqualTo(id);
		assertThat(change.get("beforeState").asString()).contains("1000").contains("ACTIVE");
		assertThat(change.get("afterState").asString()).contains("2500").contains("INACTIVE");
		assertThat(change.get("requestId").asString()).isEqualTo(requestId);

		// A second editor who still holds version 0 is refused, not silently overwritten.
		Reply stale = call("PUT", "/api/customers/" + id, admin, update.formatted(1, "ACTIVE", 0));
		assertThat(stale.status()).isEqualTo(409);
		assertThat(stale.code()).isEqualTo("STALE_VERSION");
		assertThat(call("GET", "/api/customers/" + id, admin, null).body().get("creditLimit").asLong()).isEqualTo(2500);

		// The same rule on items.
		String sku = unique("TI");
		String itemId = createItem(admin, sku).toString();
		assertThat(latestAudit(admin, itemId).get("action").asString()).isEqualTo("ITEM_CREATED");
		String itemUpdate = "{\"name\":\"Test item\",\"unit\":\"BOX\",\"unitPrice\":%d,\"status\":\"ACTIVE\",\"version\":%d}";
		assertThat(call("PUT", "/api/items/" + itemId, admin, itemUpdate.formatted(1500, 0)).status()).isEqualTo(200);
		Reply staleItem = call("PUT", "/api/items/" + itemId, admin, itemUpdate.formatted(1, 0));
		assertThat(staleItem.status()).isEqualTo(409);
		assertThat(staleItem.code()).isEqualTo("STALE_VERSION");
		assertThat(call("GET", "/api/items/" + itemId, admin, null).body().get("unitPrice").asLong()).isEqualTo(1500);
		assertThat(call("POST", "/api/items", admin, "{\"sku\":\"" + sku + "\",\"name\":\"Again\",\"unit\":\"EA\",\"unitPrice\":0}")
				.code()).isEqualTo("DUPLICATE_CODE");

		assertThat(call("POST", "/api/items", admin, "{\"sku\":\"lower case\",\"name\":\"\",\"unit\":\"EA\",\"unitPrice\":-1}").status())
				.isEqualTo(400);
		assertThat(call("PUT", "/api/items/" + UUID.randomUUID(), admin, itemUpdate.formatted(1, 0)).status()).isEqualTo(404);
	}

	@Test
	void listsArePagedByKeysetAndSearchTreatsWildcardsAsText() throws Exception {
		String admin = login(ADMIN);
		String prefix = unique("TP");
		for (int i = 1; i <= 3; i++) {
			createItem(admin, prefix + "-" + i);
		}
		JsonNode first = call("GET", "/api/items?limit=2&q=" + prefix, admin, null).body();
		assertThat(first.get("items")).hasSize(2);
		assertThat(first.get("items").get(0).get("sku").asString()).isEqualTo(prefix + "-1");
		assertThat(first.get("nextCursor").asString()).isEqualTo(prefix + "-2");
		JsonNode second = call("GET", "/api/items?limit=2&q=" + prefix + "&after=" + first.get("nextCursor").asString(), admin, null).body();
		assertThat(second.get("items")).hasSize(1);
		assertThat(second.get("items").get(0).get("sku").asString()).isEqualTo(prefix + "-3");
		assertThat(second.get("nextCursor").isNull()).isTrue();

		// "%" and "_" are searched for literally; they do not match everything.
		for (String wildcard : List.of("%", "_")) {
			String q = URLEncoder.encode(wildcard, StandardCharsets.UTF_8);
			assertThat(call("GET", "/api/items?q=" + q, admin, null).body().get("items")).as(wildcard).isEmpty();
		}
		// An oversized limit is cut down rather than obeyed.
		assertThat(call("GET", "/api/items?limit=100000", admin, null).body().get("items").size()).isLessThanOrEqualTo(200);
	}

	@Test
	void demoMasterDataIsSeededPerTenant() throws Exception {
		String nuriAdmin = login("admin@nuri.example");
		assertThat(call("GET", "/api/warehouses?limit=200", nuriAdmin, null).body().get("items").size()).isGreaterThanOrEqualTo(3);
		assertThat(call("GET", "/api/customers?limit=200", nuriAdmin, null).body().get("items").size()).isGreaterThanOrEqualTo(10);
		assertThat(call("GET", "/api/items?limit=200", nuriAdmin, null).body().get("items").size()).isGreaterThanOrEqualTo(20);
		// Both tenants may use the same SKU; uniqueness is per tenant.
		assertThat(call("GET", "/api/items?q=BEV-001", nuriAdmin, null).body().get("items")).hasSize(1);
		assertThat(call("GET", "/api/items?q=BEV-001", login(OTHER_ADMIN), null).body().get("items")).hasSize(1);
	}
}
