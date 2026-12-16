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
import java.util.function.Supplier;
import ledgerly.platform.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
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
 * Sales orders from draft to shipment and return, against a real PostgreSQL. The rules that
 * matter are about several requests arriving at once, so those are run for real with 20 threads.
 *
 * <p>Runs in the NURI tenant next to {@link CatalogInventoryIntegrationTest}; each test makes its
 * own customer, items and warehouse, so tests do not see each other's stock or credit. Two things
 * are shared by the whole tenant: the order number series and the tax rate. Tests hold
 * {@link #TENANT_ORDERS} for reading; the two tests that need the series or the tax rate to
 * themselves hold it for writing and so run alone.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SalesOrderIntegrationTest {
	static final UUID MOA = UUID.fromString("11111111-1111-4111-8111-111111111111");
	static final UUID NURI = UUID.fromString("22222222-2222-4222-8222-222222222222");
	static final String ADMIN = "admin@nuri.example";
	static final String SALES = "sales@nuri.example";
	static final String WAREHOUSE = "warehouse@nuri.example";
	static final String ACCOUNTING = "accounting@nuri.example";
	static final String OTHER_ADMIN = "admin@moa.example";
	static final String PASSWORD = "demo1234";
	static final String TENANT_ORDERS = "nuri-order-numbers-and-tax-rate";
	static final int RACERS = 20;
	/** NURI's approval limit in the demo data; orders above it need a second person. */
	static final long APPROVAL_LIMIT = 3_000_000;
	static final long AMPLE_CREDIT = 1_000_000_000_000L;
	static final Map<String, String> COOKIES = new ConcurrentHashMap<>();
	static final Map<String, UUID> USER_IDS = new ConcurrentHashMap<>();

	@Value("${local.server.port}") int port;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate transactions;
	@Autowired JsonMapper json;
	final HttpClient http = HttpClient.newHttpClient();

	@AfterEach
	void clearScope() {
		TenantContext.clear();
	}

	// --- Helpers ------------------------------------------------------------------------------

	record Reply(int status, JsonNode body) {
		String code() {
			return body.get("code").asString();
		}

		String text(String field) {
			return body.get(field).asString();
		}

		UUID id() {
			return UUID.fromString(text("id"));
		}
	}

	record Figures(long onHand, long reserved) {}

	/** One customer, one warehouse and the items of one test. */
	record World(UUID customerId, UUID warehouseId) {}

	Reply call(String method, String path, String cookie, String body, String... headers) {
		try {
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
			if (cookie == null && response.statusCode() == 200) {
				COOKIES.put(json.readTree(body).get("email").asString(),
						response.headers().firstValue("Set-Cookie").map(c -> c.substring(0, c.indexOf(';'))).orElseThrow());
			}
			return new Reply(response.statusCode(), response.body().isBlank() ? null : json.readTree(response.body()));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** One login per account for the whole class; sessions live in the database. */
	String login(String email) {
		synchronized (email.intern()) {
			if (!COOKIES.containsKey(email)) {
				Reply reply = call("POST", "/api/auth/login", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
				assertThat(reply.status()).isEqualTo(200);
				USER_IDS.put(email, UUID.fromString(reply.text("userId")));
			}
			return COOKIES.get(email);
		}
	}

	UUID userId(String email) {
		login(email);
		return USER_IDS.get(email);
	}

	<T> T scoped(UUID tenantId, String email, Supplier<T> work) {
		UUID userId = userId(email);
		TenantContext.set(tenantId, userId);
		try {
			return transactions.execute(status -> work.get());
		} finally {
			TenantContext.clear();
		}
	}

	<T> T asAdmin(Supplier<T> work) {
		return scoped(NURI, ADMIN, work);
	}

	static String unique(String prefix) {
		return prefix + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
	}

	UUID newItem(long unitPrice) {
		Reply reply = call("POST", "/api/items", login(ADMIN),
				"{\"sku\":\"" + unique("SI") + "\",\"name\":\"Order test item\",\"unit\":\"EA\",\"unitPrice\":" + unitPrice + "}");
		assertThat(reply.status()).isEqualTo(201);
		return reply.id();
	}

	UUID newCustomer(long creditLimit) {
		Reply reply = call("POST", "/api/customers", login(ADMIN),
				"{\"code\":\"" + unique("SC") + "\",\"name\":\"Order test customer\",\"creditLimit\":" + creditLimit + "}");
		assertThat(reply.status()).isEqualTo(201);
		return reply.id();
	}

	World newWorld(long creditLimit) {
		Reply warehouse = call("POST", "/api/warehouses", login(ADMIN), "{\"code\":\"" + unique("SW") + "\",\"name\":\"Order test warehouse\"}");
		assertThat(warehouse.status()).isEqualTo(201);
		return new World(newCustomer(creditLimit), warehouse.id());
	}

	void receive(World world, UUID itemId, long quantity) {
		Reply reply = call("POST", "/api/inventory/receipts", login(ADMIN),
				"{\"itemId\":\"" + itemId + "\",\"warehouseId\":\"" + world.warehouseId() + "\",\"quantity\":" + quantity + "}",
				"Idempotency-Key", UUID.randomUUID().toString());
		assertThat(reply.status()).isEqualTo(201);
	}

	/** {@code itemsAndQuantities} alternates item id and quantity. */
	static String orderBody(World world, Integer version, Object... itemsAndQuantities) {
		StringBuilder lines = new StringBuilder();
		for (int i = 0; i < itemsAndQuantities.length; i += 2) {
			lines.append(i == 0 ? "" : ",").append("{\"itemId\":\"").append(itemsAndQuantities[i]).append("\",\"quantity\":")
					.append(itemsAndQuantities[i + 1]).append("}");
		}
		return "{\"customerId\":\"" + world.customerId() + "\",\"warehouseId\":\"" + world.warehouseId() + "\",\"lines\":[" + lines
				+ "]" + (version == null ? "" : ",\"version\":" + version) + "}";
	}

	Reply createOrder(String email, World world, Object... itemsAndQuantities) {
		Reply reply = call("POST", "/api/orders", login(email), orderBody(world, null, itemsAndQuantities));
		assertThat(reply.status()).as(String.valueOf(reply.body())).isEqualTo(201);
		return reply;
	}

	Reply order(UUID orderId) {
		return call("GET", "/api/orders/" + orderId, login(ADMIN), null);
	}

	/** Posts an action that carries the version the caller saw, read fresh unless given. */
	Reply act(String email, UUID orderId, String action, String reason) {
		int version = order(orderId).body().get("version").asInt();
		return call("POST", "/api/orders/" + orderId + "/" + action, login(email),
				"{\"version\":" + version + (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}");
	}

	/** Creates an order as sales and submits it; the reply is the order after submission. */
	Reply submitted(World world, Object... itemsAndQuantities) {
		Reply created = createOrder(SALES, world, itemsAndQuantities);
		Reply submitted = act(SALES, created.id(), "submit", null);
		assertThat(submitted.status()).as(String.valueOf(submitted.body())).isEqualTo(200);
		return submitted;
	}

	static JsonNode line(Reply order, UUID itemId) {
		for (JsonNode line : order.body().get("lines")) {
			if (line.get("itemId").asString().equals(itemId.toString())) {
				return line;
			}
		}
		throw new AssertionError("no line for item " + itemId);
	}

	static UUID lineId(Reply order, UUID itemId) {
		return UUID.fromString(line(order, itemId).get("id").asString());
	}

	/** {@code linesAndQuantities} alternates a line id and a quantity. */
	static String quantities(Object... linesAndQuantities) {
		StringBuilder lines = new StringBuilder();
		for (int i = 0; i < linesAndQuantities.length; i += 2) {
			lines.append(i == 0 ? "" : ",").append("{\"lineId\":\"").append(linesAndQuantities[i]).append("\",\"quantity\":")
					.append(linesAndQuantities[i + 1]).append("}");
		}
		return "\"lines\":[" + lines + "]";
	}

	Reply ship(String email, UUID orderId, UUID key, Object... linesAndQuantities) {
		return call("POST", "/api/orders/" + orderId + "/shipments", login(email), "{" + quantities(linesAndQuantities) + "}",
				"Idempotency-Key", key.toString());
	}

	Reply returnGoods(String email, UUID shipmentId, UUID key, Object... linesAndQuantities) {
		return call("POST", "/api/shipments/" + shipmentId + "/returns", login(email),
				"{\"reason\":\"damaged in transit\"," + quantities(linesAndQuantities) + "}", "Idempotency-Key", key.toString());
	}

	Figures balance(World world, UUID itemId) {
		return asAdmin(() -> jdbc.query("SELECT on_hand, reserved FROM stock_balances WHERE item_id = ? AND warehouse_id = ?",
				(rs, i) -> new Figures(rs.getLong(1), rs.getLong(2)), itemId, world.warehouseId())
				.stream().findFirst().orElse(new Figures(0, 0)));
	}

	long movementTotal(World world, UUID itemId, String type) {
		return asAdmin(() -> jdbc.queryForObject("""
				SELECT coalesce(sum(quantity), 0)::bigint FROM stock_movements
				WHERE item_id = ? AND warehouse_id = ? AND type = ?""", Long.class, itemId, world.warehouseId(), type));
	}

	/** Runs the tasks on as many threads, all released at the same instant. */
	<T> List<T> race(List<Callable<T>> tasks) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<T>> futures = new ArrayList<>();
			for (Callable<T> task : tasks) {
				futures.add(pool.submit(() -> {
					start.await();
					return task.call();
				}));
			}
			start.countDown();
			List<T> results = new ArrayList<>();
			for (Future<T> future : futures) {
				results.add(future.get(180, TimeUnit.SECONDS));
			}
			return results;
		} finally {
			pool.shutdownNow();
		}
	}

	<T> List<T> race(int count, Callable<T> task) throws Exception {
		List<Callable<T>> tasks = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			tasks.add(task);
		}
		return race(tasks);
	}

	static long sequence(String documentNo) {
		return Long.parseLong(documentNo.substring(documentNo.lastIndexOf('-') + 1));
	}

	// --- The whole path -----------------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void anOrderGoesFromDraftThroughTwoShipmentsToShipped() {
		World world = newWorld(AMPLE_CREDIT);
		UUID first = newItem(1_500);
		UUID second = newItem(333);
		receive(world, first, 10);
		receive(world, second, 3);

		Reply draft = createOrder(SALES, world, first, 10, second, 3);
		assertThat(draft.text("status")).isEqualTo("DRAFT");
		assertThat(draft.text("orderNo")).matches("NURI-SO-\\d{4}-\\d{6}");
		assertThat(draft.body().get("subtotal").asLong()).isEqualTo(15_999);
		// 10% of 15,999 is 1,599.9; tax is rounded half up once, on the order's subtotal.
		assertThat(draft.body().get("tax").asLong()).isEqualTo(1_600);
		assertThat(draft.body().get("total").asLong()).isEqualTo(17_599);
		assertThat(draft.body().get("taxRateBps").asInt()).isEqualTo(1_000);
		assertThat(line(draft, second).get("lineTotal").asLong()).isEqualTo(999);
		assertThat(balance(world, first)).as("a draft reserves nothing").isEqualTo(new Figures(10, 0));

		Reply confirmed = act(SALES, draft.id(), "submit", null);
		assertThat(confirmed.text("status")).isEqualTo("CONFIRMED");
		assertThat(confirmed.body().get("approvalReasons")).isEmpty();
		assertThat(line(confirmed, first).get("reservedQty").asLong()).isEqualTo(10);
		assertThat(line(confirmed, second).get("reservedQty").asLong()).isEqualTo(3);
		assertThat(balance(world, first)).isEqualTo(new Figures(10, 10));

		Reply shipmentOne = ship(WAREHOUSE, draft.id(), UUID.randomUUID(), lineId(confirmed, first), 4);
		assertThat(shipmentOne.status()).isEqualTo(201);
		assertThat(shipmentOne.text("shipmentNo")).matches("NURI-SH-\\d{4}-\\d{6}");
		Reply partial = order(draft.id());
		assertThat(partial.text("status")).isEqualTo("PARTIALLY_SHIPPED");
		assertThat(line(partial, first).get("shippedQty").asLong()).isEqualTo(4);
		assertThat(line(partial, first).get("reservedQty").asLong()).isEqualTo(6);
		assertThat(balance(world, first)).isEqualTo(new Figures(6, 6));
		assertThat(balance(world, second)).isEqualTo(new Figures(3, 3));

		Reply shipmentTwo = ship(WAREHOUSE, draft.id(), UUID.randomUUID(), lineId(confirmed, first), 6, lineId(confirmed, second), 3);
		assertThat(shipmentTwo.status()).isEqualTo(201);
		assertThat(sequence(shipmentTwo.text("shipmentNo"))).isGreaterThan(sequence(shipmentOne.text("shipmentNo")));
		Reply shipped = order(draft.id());
		assertThat(shipped.text("status")).isEqualTo("SHIPPED");
		assertThat(line(shipped, first).get("shippedQty").asLong()).isEqualTo(10);
		assertThat(line(shipped, second).get("shippedQty").asLong()).isEqualTo(3);
		assertThat(shipped.body().get("total").asLong()).as("shipping does not change amounts").isEqualTo(17_599);
		assertThat(balance(world, first)).isEqualTo(new Figures(0, 0));
		assertThat(balance(world, second)).isEqualTo(new Figures(0, 0));
		assertThat(movementTotal(world, first, "RESERVE")).isEqualTo(10);
		assertThat(movementTotal(world, first, "SHIPMENT")).isEqualTo(10);
		assertThat(movementTotal(world, second, "SHIPMENT")).isEqualTo(3);

		// The timeline tells the same story, with who did it and the documents attached.
		JsonNode timeline = call("GET", "/api/orders/" + draft.id() + "/timeline", login(ACCOUNTING), null).body();
		List<String> actions = new ArrayList<>();
		timeline.forEach(entry -> actions.add(entry.get("action").asString()));
		assertThat(actions).containsExactly("ORDER_CREATED", "ORDER_SUBMITTED", "ORDER_ALLOCATED", "ORDER_SHIPPED", "ORDER_SHIPPED");
		assertThat(timeline.get(1).get("fromStatus").asString()).isEqualTo("DRAFT");
		assertThat(timeline.get(1).get("toStatus").asString()).isEqualTo("CONFIRMED");
		assertThat(timeline.get(1).get("actorUserId").asString()).isEqualTo(userId(SALES).toString());
		assertThat(timeline.get(1).get("requestId").asString()).isNotBlank();
		assertThat(timeline.get(3).get("actorName").asString()).isEqualTo("누리 창고");
		assertThat(timeline.get(3).get("toStatus").asString()).isEqualTo("PARTIALLY_SHIPPED");
		assertThat(timeline.get(3).get("document").get("number").asString()).isEqualTo(shipmentOne.text("shipmentNo"));
		assertThat(timeline.get(4).get("toStatus").asString()).isEqualTo("SHIPPED");
		assertThat(timeline.get(4).get("document").get("lines")).hasSize(2);

		// The list filters by status and pages by keyset.
		JsonNode page = call("GET", "/api/orders?status=SHIPPED&limit=1", login(SALES), null).body();
		assertThat(page.get("items")).hasSize(1);
		assertThat(page.get("items").get(0).get("status").asString()).isEqualTo("SHIPPED");
		assertThat(call("GET", "/api/orders?limit=100000", login(SALES), null).body().get("items").size()).isLessThanOrEqualTo(200);
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void taxIsRoundedHalfUpOnTheSubtotal() {
		World world = newWorld(AMPLE_CREDIT);
		// At 10%: 4 -> 0.4 -> 0, 5 -> 0.5 -> 1, 15 -> 1.5 -> 2, and three lines of 5 are taxed as 15, not as 1 + 1 + 1.
		assertThat(createOrder(SALES, world, newItem(4), 1).body().get("tax").asLong()).isZero();
		assertThat(createOrder(SALES, world, newItem(5), 1).body().get("tax").asLong()).isEqualTo(1);
		Reply three = createOrder(SALES, world, newItem(5), 1, newItem(5), 1, newItem(5), 1);
		assertThat(three.body().get("subtotal").asLong()).isEqualTo(15);
		assertThat(three.body().get("tax").asLong()).isEqualTo(2);
		assertThat(three.body().get("total").asLong()).isEqualTo(17);
	}

	// --- Numbers ------------------------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ_WRITE)
	void orderNumbersHaveNoGapsAndNoDuplicatesUnderConcurrency() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		long before = sequence(createOrder(SALES, world, item, 1).text("orderNo"));

		List<Reply> replies = race(RACERS, () -> call("POST", "/api/orders", login(SALES), orderBody(world, null, item, 1)));

		assertThat(replies).allMatch(r -> r.status() == 201);
		List<Long> numbers = replies.stream().map(r -> sequence(r.text("orderNo"))).sorted().toList();
		List<Long> expected = new ArrayList<>();
		for (long n = before + 1; n <= before + RACERS; n++) {
			expected.add(n);
		}
		assertThat(numbers).as("20 consecutive numbers right after the last one").isEqualTo(expected);

		// A creation that is refused takes no number: the next order continues the series.
		assertThat(call("POST", "/api/orders", login(SALES), orderBody(world, null, UUID.randomUUID(), 1)).status()).isEqualTo(404);
		assertThat(sequence(createOrder(SALES, world, item, 1).text("orderNo"))).isEqualTo(before + RACERS + 1);
	}

	// --- Allocation under competition ---------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void twoOrdersCompetingForTheSameStockNeverReserveMoreThanThereIs() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 5);
		UUID one = createOrder(SALES, world, item, 4).id();
		UUID two = createOrder(SALES, world, item, 4).id();

		List<Reply> replies = race(List.of(() -> act(SALES, one, "submit", null), () -> act(SALES, two, "submit", null)));

		assertThat(replies).allMatch(r -> r.status() == 200 && r.text("status").equals("CONFIRMED"));
		List<Long> reserved = replies.stream().map(r -> line(r, item).get("reservedQty").asLong()).sorted().toList();
		assertThat(reserved).as("one order got all 4, the other the last 1").containsExactly(1L, 4L);
		List<Long> backordered = replies.stream().map(r -> line(r, item).get("backorderedQty").asLong()).sorted().toList();
		assertThat(backordered).containsExactly(0L, 3L);
		assertThat(balance(world, item)).isEqualTo(new Figures(5, 5));
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void twentyOrdersCompetingForTwoItemsShareExactlyWhatIsAvailable() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID a = newItem(1_000);
		UUID b = newItem(1_000);
		// Confirmed while the warehouse is empty: everything is backordered.
		// Four customers, so that the submissions below queue on the stock and not on one customer's credit check.
		List<World> buyers = List.of(world, new World(newCustomer(AMPLE_CREDIT), world.warehouseId()),
				new World(newCustomer(AMPLE_CREDIT), world.warehouseId()), new World(newCustomer(AMPLE_CREDIT), world.warehouseId()));
		List<Callable<Reply>> creations = new ArrayList<>();
		for (int i = 0; i < RACERS; i++) {
			World buyer = buyers.get(i % buyers.size());
			creations.add(() -> createOrder(SALES, buyer, a, 2, b, 3));
		}
		List<UUID> orderIds = new ArrayList<>();
		for (Reply reply : race(creations)) {
			orderIds.add(reply.id());
		}
		// Half of the orders list the items the other way round; the lock order must not depend on that.
		List<Callable<Reply>> edits = new ArrayList<>();
		for (int i = 0; i < RACERS; i += 2) {
			UUID id = orderIds.get(i);
			World buyer = buyers.get(i % buyers.size());
			edits.add(() -> call("PUT", "/api/orders/" + id, login(SALES), orderBody(buyer, 0, b, 3, a, 2)));
		}
		assertThat(race(edits)).allMatch(r -> r.status() == 200);
		for (Reply reply : race(orderIds.stream().<Callable<Reply>>map(id -> () -> act(SALES, id, "submit", null)).toList())) {
			assertThat(reply.text("status")).isEqualTo("CONFIRMED");
			assertThat(line(reply, a).get("backorderedQty").asLong()).isEqualTo(2);
		}
		receive(world, a, 25); // enough for 12 orders and one unit more; 40 are wanted
		receive(world, b, 31); // enough for 10 orders and one unit more; 60 are wanted

		List<Reply> allocated = race(orderIds.stream()
				.<Callable<Reply>>map(id -> () -> call("POST", "/api/orders/" + id + "/allocate", login(WAREHOUSE), null)).toList());

		assertThat(allocated).as("no deadlock, no error").allMatch(r -> r.status() == 200);
		long reservedA = allocated.stream().mapToLong(r -> line(r, a).get("reservedQty").asLong()).sum();
		long reservedB = allocated.stream().mapToLong(r -> line(r, b).get("reservedQty").asLong()).sum();
		assertThat(reservedA).isEqualTo(25);
		assertThat(reservedB).isEqualTo(31);
		assertThat(allocated.stream().mapToLong(r -> line(r, a).get("backorderedQty").asLong()).sum()).isEqualTo(15);
		assertThat(allocated.stream().mapToLong(r -> line(r, b).get("backorderedQty").asLong()).sum()).isEqualTo(29);
		assertThat(balance(world, a)).isEqualTo(new Figures(25, 25));
		assertThat(balance(world, b)).isEqualTo(new Figures(31, 31));

		// After the missing stock arrives, allocating again fills every backorder and nothing more.
		receive(world, a, 20);
		receive(world, b, 40);
		for (Reply reply : race(orderIds.stream()
				.<Callable<Reply>>map(id -> () -> call("POST", "/api/orders/" + id + "/allocate", login(SALES), null)).toList())) {
			assertThat(line(reply, a).get("reservedQty").asLong()).isEqualTo(2);
			assertThat(line(reply, b).get("backorderedQty").asLong()).isZero();
		}
		assertThat(balance(world, a)).isEqualTo(new Figures(45, 40));
		assertThat(balance(world, b)).isEqualTo(new Figures(71, 60));
	}

	// --- Shipments under competition ----------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void concurrentShipmentsWithDifferentKeysShipExactlyWhatIsReserved() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 12);
		Reply order = submitted(world, item, 10);
		UUID lineId = lineId(order, item);

		List<Reply> replies = race(RACERS, () -> ship(WAREHOUSE, order.id(), UUID.randomUUID(), lineId, 1));

		assertThat(replies).filteredOn(r -> r.status() == 201).hasSize(10);
		assertThat(replies).filteredOn(r -> r.status() == 409).hasSize(10);
		assertThat(replies.stream().filter(r -> r.status() == 201).map(r -> r.text("shipmentNo")).distinct()).hasSize(10);
		Reply after = order(order.id());
		assertThat(after.text("status")).isEqualTo("SHIPPED");
		assertThat(line(after, item).get("shippedQty").asLong()).isEqualTo(10);
		assertThat(line(after, item).get("reservedQty").asLong()).isZero();
		assertThat(balance(world, item)).isEqualTo(new Figures(2, 0));
		assertThat(movementTotal(world, item, "SHIPMENT")).isEqualTo(10);
		assertThat(call("GET", "/api/orders/" + order.id() + "/shipments", login(ADMIN), null).body()).hasSize(10);
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void concurrentShipmentsWithTheSameKeyPostOneShipment() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 10);
		Reply order = submitted(world, item, 10);
		UUID lineId = lineId(order, item);
		UUID key = UUID.randomUUID();

		List<Reply> replies = race(RACERS, () -> ship(WAREHOUSE, order.id(), key, lineId, 5));

		assertThat(replies).filteredOn(r -> r.status() == 201).hasSize(1);
		assertThat(replies).filteredOn(r -> r.status() == 200).hasSize(RACERS - 1);
		assertThat(replies.stream().map(Reply::id).distinct()).hasSize(1);
		assertThat(line(order(order.id()), item).get("shippedQty").asLong()).isEqualTo(5);
		assertThat(balance(world, item)).isEqualTo(new Figures(5, 5));
		assertThat(call("GET", "/api/orders/" + order.id() + "/shipments", login(ADMIN), null).body()).hasSize(1);

		// The key belongs to that request: other content is refused, and a key is required at all.
		Reply other = ship(WAREHOUSE, order.id(), key, lineId, 4);
		assertThat(other.status()).isEqualTo(409);
		assertThat(other.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
		Reply missing = call("POST", "/api/orders/" + order.id() + "/shipments", login(WAREHOUSE), "{" + quantities(lineId, 1) + "}");
		assertThat(missing.status()).isEqualTo(400);
		assertThat(missing.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
		assertThat(balance(world, item)).isEqualTo(new Figures(5, 5));
	}

	// --- Approval -----------------------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void anOrderAboveTheLimitNeedsASecondPersonAndNobodyApprovesTheirOwn() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000_000);
		receive(world, item, 10);

		// Sales writes an order of 4,400,000 against a limit of 3,000,000.
		Reply pending = submitted(world, item, 4);
		assertThat(pending.body().get("total").asLong()).isGreaterThan(APPROVAL_LIMIT);
		assertThat(pending.text("status")).isEqualTo("PENDING_APPROVAL");
		assertThat(pending.body().get("approvalReasons").get(0).asString()).isEqualTo("ORDER_LIMIT");
		assertThat(pending.body().get("approvalReasons")).hasSize(1);
		assertThat(balance(world, item)).as("nothing is reserved before approval").isEqualTo(new Figures(10, 0));
		assertThat(act(SALES, pending.id(), "approve", null).status()).as("sales has no approval permission").isEqualTo(403);

		// The approver saw an older version: refused.
		Reply stale = call("POST", "/api/orders/" + pending.id() + "/approve", login(ACCOUNTING), "{\"version\":0}");
		assertThat(stale.status()).isEqualTo(409);
		assertThat(stale.code()).isEqualTo("STALE_VERSION");

		// Accounting sends it back; sales makes it smaller and it then needs no approval.
		assertThat(act(ACCOUNTING, pending.id(), "reject", null).status()).as("a rejection needs a reason").isEqualTo(400);
		Reply rejected = act(ACCOUNTING, pending.id(), "reject", "over budget");
		assertThat(rejected.text("status")).isEqualTo("DRAFT");
		assertThat(rejected.text("rejectionReason")).isEqualTo("over budget");
		Reply smaller = call("PUT", "/api/orders/" + pending.id(), login(SALES),
				orderBody(world, rejected.body().get("version").asInt(), item, 2));
		assertThat(smaller.status()).isEqualTo(200);
		Reply resubmitted = act(SALES, pending.id(), "submit", null);
		assertThat(resubmitted.text("status")).isEqualTo("CONFIRMED");
		assertThat(resubmitted.body().get("approvalReasons")).isEmpty();
		assertThat(resubmitted.body().get("approvedBy").isNull()).isTrue();

		// An admin may approve, but not an order the admin wrote.
		Reply own = createOrder(ADMIN, world, item, 5);
		assertThat(act(ADMIN, own.id(), "submit", null).text("status")).isEqualTo("PENDING_APPROVAL");
		Reply self = act(ADMIN, own.id(), "approve", null);
		assertThat(self.status()).isEqualTo(409);
		assertThat(self.code()).isEqualTo("SELF_APPROVAL");
		assertThat(act(ADMIN, own.id(), "reject", "changed my mind").code()).isEqualTo("SELF_APPROVAL");
		assertThat(order(own.id()).text("status")).isEqualTo("PENDING_APPROVAL");

		// Someone else with the permission approves; only then is stock reserved.
		Reply approved = act(ACCOUNTING, own.id(), "approve", null);
		assertThat(approved.status()).isEqualTo(200);
		assertThat(approved.text("status")).isEqualTo("CONFIRMED");
		assertThat(approved.text("approvedBy")).isEqualTo(userId(ACCOUNTING).toString());
		assertThat(line(approved, item).get("reservedQty").asLong()).isEqualTo(5);
		assertThat(balance(world, item)).isEqualTo(new Figures(10, 7));

		// The database refuses a self-approval even when written by hand.
		assertThatThrownBy(() -> asAdmin(() -> jdbc.update(
				"UPDATE sales_orders SET approved_by = created_by, approved_at = now() WHERE id = ?", own.id())))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("check constraint");

		List<String> actions = new ArrayList<>();
		JsonNode timeline = call("GET", "/api/orders/" + pending.id() + "/timeline", login(SALES), null).body();
		timeline.forEach(entry -> actions.add(entry.get("action").asString()));
		assertThat(actions).containsExactly("ORDER_CREATED", "ORDER_SUBMITTED", "ORDER_REJECTED", "ORDER_UPDATED",
				"ORDER_SUBMITTED", "ORDER_ALLOCATED");
		assertThat(timeline.get(2).get("reason").asString()).isEqualTo("over budget");
		assertThat(timeline.get(2).get("toStatus").asString()).isEqualTo("DRAFT");
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void ordersBeyondTheCustomersCreditNeedApprovalEvenWhenSubmittedTogether() throws Exception {
		World world = newWorld(10_000); // room for three orders of 3,300
		UUID item = newItem(1_000);
		List<UUID> orderIds = new ArrayList<>();
		for (Reply created : race(RACERS, () -> createOrder(SALES, world, item, 3))) {
			orderIds.add(created.id());
		}

		List<Reply> replies = race(orderIds.stream().<Callable<Reply>>map(id -> () -> act(SALES, id, "submit", null)).toList());

		assertThat(replies).allMatch(r -> r.status() == 200);
		assertThat(replies).filteredOn(r -> r.text("status").equals("CONFIRMED")).hasSize(3);
		List<Reply> pending = replies.stream().filter(r -> r.text("status").equals("PENDING_APPROVAL")).toList();
		assertThat(pending).hasSize(RACERS - 3);
		assertThat(pending).allMatch(r -> r.body().get("approvalReasons").get(0).asString().equals("CREDIT_LIMIT"));

		// Inactive master data cannot be ordered.
		String admin = login(ADMIN);
		UUID inactiveItem = newItem(1_000);
		assertThat(call("PUT", "/api/items/" + inactiveItem, admin,
				"{\"name\":\"Order test item\",\"unit\":\"EA\",\"unitPrice\":1000,\"status\":\"INACTIVE\",\"version\":0}").status()).isEqualTo(200);
		Reply withInactiveItem = call("POST", "/api/orders", login(SALES), orderBody(world, null, inactiveItem, 1));
		assertThat(withInactiveItem.status()).isEqualTo(409);
		assertThat(withInactiveItem.code()).isEqualTo("ITEM_INACTIVE");

		UUID draft = createOrder(SALES, world, item, 1).id();
		assertThat(call("PUT", "/api/customers/" + world.customerId(), admin,
				"{\"name\":\"Order test customer\",\"creditLimit\":10000,\"status\":\"INACTIVE\",\"version\":0}").status()).isEqualTo(200);
		Reply forInactiveCustomer = call("POST", "/api/orders", login(SALES), orderBody(world, null, item, 1));
		assertThat(forInactiveCustomer.status()).isEqualTo(409);
		assertThat(forInactiveCustomer.code()).isEqualTo("CUSTOMER_INACTIVE");
		assertThat(act(SALES, draft, "submit", null).code()).as("a draft written earlier cannot be submitted either")
				.isEqualTo("CUSTOMER_INACTIVE");
	}

	// --- More races ---------------------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void twentyApprovalsOfOneOrderApproveAndAllocateItOnce() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000_000);
		receive(world, item, 10);
		Reply pending = submitted(world, item, 4);
		assertThat(pending.text("status")).isEqualTo("PENDING_APPROVAL");
		String body = "{\"version\":" + pending.body().get("version").asInt() + "}";

		// Accounting and the admin both may approve, and both press the button ten times at once.
		List<Callable<Reply>> tasks = new ArrayList<>();
		for (int i = 0; i < RACERS; i++) {
			String approver = i % 2 == 0 ? ACCOUNTING : ADMIN;
			tasks.add(() -> call("POST", "/api/orders/" + pending.id() + "/approve", login(approver), body));
		}
		List<Reply> replies = race(tasks);

		assertThat(replies).filteredOn(r -> r.status() == 200).hasSize(1);
		assertThat(replies).filteredOn(r -> r.status() == 409)
				.hasSize(RACERS - 1).allMatch(r -> List.of("STALE_VERSION", "ILLEGAL_TRANSITION").contains(r.code()));
		Reply approved = order(pending.id());
		assertThat(approved.text("status")).isEqualTo("CONFIRMED");
		assertThat(line(approved, item).get("reservedQty").asLong()).isEqualTo(4);
		assertThat(balance(world, item)).as("reserved once, not once per approval").isEqualTo(new Figures(10, 4));
		assertThat(movementTotal(world, item, "RESERVE")).isEqualTo(4);
		List<String> actions = new ArrayList<>();
		call("GET", "/api/orders/" + pending.id() + "/timeline", login(SALES), null).body()
				.forEach(entry -> actions.add(entry.get("action").asString()));
		assertThat(actions).containsExactly("ORDER_CREATED", "ORDER_SUBMITTED", "ORDER_APPROVED", "ORDER_ALLOCATED");
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void aCancellationRacingWithAShipmentLetsExactlyOneOfThemWin() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		int pairs = RACERS / 2;
		receive(world, item, pairs * 5L);
		List<Reply> orders = race(pairs, () -> submitted(world, item, 5));
		assertThat(balance(world, item)).isEqualTo(new Figures(pairs * 5L, pairs * 5L));

		// For each of ten orders, sales cancels at the moment the warehouse ships.
		List<Callable<Reply>> tasks = new ArrayList<>();
		for (Reply order : orders) {
			tasks.add(() -> call("POST", "/api/orders/" + order.id() + "/cancel", login(SALES),
					"{\"version\":" + order.body().get("version").asInt() + ",\"reason\":\"customer withdrew\"}"));
			tasks.add(() -> ship(WAREHOUSE, order.id(), UUID.randomUUID(), lineId(order, item), 5));
		}
		List<Reply> replies = race(tasks);

		long shipped = 0;
		long cancelled = 0;
		for (int i = 0; i < pairs; i++) {
			Reply cancel = replies.get(2 * i);
			Reply shipment = replies.get(2 * i + 1);
			Reply after = order(orders.get(i).id());
			assertThat(List.of(cancel.status(), shipment.status())).as("exactly one wins: %s / %s", cancel.body(), shipment.body())
					.containsExactlyInAnyOrder(cancel.status() == 200 ? 200 : 201, 409);
			assertThat(line(after, item).get("reservedQty").asLong()).isZero();
			if (cancel.status() == 200) {
				assertThat(shipment.code()).isEqualTo("ILLEGAL_TRANSITION");
				assertThat(after.text("status")).isEqualTo("CANCELLED");
				assertThat(line(after, item).get("shippedQty").asLong()).isZero();
				cancelled++;
			} else {
				assertThat(cancel.code()).isIn("STALE_VERSION", "ILLEGAL_TRANSITION");
				assertThat(after.text("status")).isEqualTo("SHIPPED");
				assertThat(line(after, item).get("shippedQty").asLong()).isEqualTo(5);
				shipped++;
			}
		}
		assertThat(shipped + cancelled).isEqualTo(pairs);
		assertThat(balance(world, item)).isEqualTo(new Figures((pairs - shipped) * 5, 0));
		assertThat(movementTotal(world, item, "SHIPMENT")).isEqualTo(shipped * 5);
		assertThat(movementTotal(world, item, "RELEASE")).isEqualTo(cancelled * 5);
		assertThat(movementTotal(world, item, "RESERVE")).isEqualTo(pairs * 5L);
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void twentyReturnsOfOneShipmentLineNeverReturnMoreThanShipped() throws Exception {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 10);
		Reply order = submitted(world, item, 10);
		Reply shipment = ship(WAREHOUSE, order.id(), UUID.randomUUID(), lineId(order, item), 10);
		UUID shipmentLine = UUID.fromString(shipment.body().get("lines").get(0).get("id").asString());

		// Twenty returns of one unit each, every one with its own key, against ten shipped units.
		List<Reply> replies = race(RACERS, () -> returnGoods(WAREHOUSE, shipment.id(), UUID.randomUUID(), shipmentLine, 1));

		assertThat(replies).filteredOn(r -> r.status() == 201).hasSize(10);
		assertThat(replies).filteredOn(r -> r.status() == 409 && r.code().equals("RETURN_EXCEEDS_SHIPPED")).hasSize(RACERS - 10);
		assertThat(line(order(order.id()), item).get("returnedQty").asLong()).isEqualTo(10);
		assertThat(balance(world, item)).isEqualTo(new Figures(10, 0));
		assertThat(movementTotal(world, item, "RETURN")).isEqualTo(10);
		assertThat(call("GET", "/api/orders/" + order.id() + "/returns", login(SALES), null).body()).hasSize(10);
		JsonNode posted = call("GET", "/api/orders/" + order.id() + "/shipments", login(SALES), null).body().get(0).get("lines").get(0);
		assertThat(posted.get("returnedQty").asLong()).isEqualTo(10);
	}

	// --- Snapshots ----------------------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ_WRITE)
	void laterPriceAndTaxChangesDoNotReachAnExistingOrder() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		String admin = login(ADMIN);
		Reply confirmed = submitted(world, item, 7);
		Reply untouchedDraft = createOrder(SALES, world, item, 7);
		assertThat(confirmed.body().get("total").asLong()).isEqualTo(7_700);

		JsonNode tenant = call("GET", "/api/tenant", admin, null).body();
		String settings = "{\"name\":\"" + tenant.get("name").asString() + "\",\"taxRateBps\":%d,\"orderApprovalLimit\":"
				+ tenant.get("orderApprovalLimit").asLong() + ",\"documentPrefix\":\"NURI\",\"version\":%d}";
		try {
			assertThat(call("PUT", "/api/tenant/settings", admin, settings.formatted(2_500, tenant.get("version").asInt())).status())
					.isEqualTo(200);
			assertThat(call("PUT", "/api/items/" + item, admin,
					"{\"name\":\"Order test item\",\"unit\":\"EA\",\"unitPrice\":9999,\"status\":\"ACTIVE\",\"version\":0}").status())
					.isEqualTo(200);

			for (UUID id : List.of(confirmed.id(), untouchedDraft.id())) {
				Reply same = order(id);
				assertThat(line(same, item).get("unitPrice").asLong()).isEqualTo(1_000);
				assertThat(same.body().get("taxRateBps").asInt()).isEqualTo(1_000);
				assertThat(same.body().get("subtotal").asLong()).isEqualTo(7_000);
				assertThat(same.body().get("tax").asLong()).isEqualTo(700);
				assertThat(same.body().get("total").asLong()).isEqualTo(7_700);
			}
			// Shipping the old order still uses its own figures.
			receive(world, item, 7);
			Reply allocated = call("POST", "/api/orders/" + confirmed.id() + "/allocate", login(SALES), null);
			assertThat(ship(WAREHOUSE, confirmed.id(), UUID.randomUUID(), lineId(allocated, item), 7).status()).isEqualTo(201);
			assertThat(order(confirmed.id()).body().get("total").asLong()).isEqualTo(7_700);

			// A new order, and a draft that is saved again, take today's price and rate.
			Reply fresh = createOrder(SALES, world, item, 1);
			assertThat(fresh.body().get("taxRateBps").asInt()).isEqualTo(2_500);
			assertThat(fresh.body().get("subtotal").asLong()).isEqualTo(9_999);
			assertThat(fresh.body().get("tax").asLong()).as("25% of 9,999 is 2,499.75").isEqualTo(2_500);
			Reply saved = call("PUT", "/api/orders/" + untouchedDraft.id(), login(SALES), orderBody(world, 0, item, 7));
			assertThat(line(saved, item).get("unitPrice").asLong()).isEqualTo(9_999);
			assertThat(saved.body().get("taxRateBps").asInt()).isEqualTo(2_500);
		} finally {
			int current = call("GET", "/api/tenant", admin, null).body().get("version").asInt();
			assertThat(call("PUT", "/api/tenant/settings", admin, settings.formatted(1_000, current)).status()).isEqualTo(200);
		}
	}

	// --- Cancel, close, return ----------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void cancelAndCloseReleaseReservationsAndNothingIsDeleted() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 10);

		Reply toCancel = submitted(world, item, 5);
		assertThat(balance(world, item)).isEqualTo(new Figures(10, 5));
		assertThat(act(SALES, toCancel.id(), "cancel", null).status()).as("a cancellation needs a reason").isEqualTo(400);
		Reply cancelled = act(SALES, toCancel.id(), "cancel", "customer withdrew");
		assertThat(cancelled.text("status")).isEqualTo("CANCELLED");
		assertThat(cancelled.text("closeReason")).isEqualTo("customer withdrew");
		assertThat(line(cancelled, item).get("reservedQty").asLong()).isZero();
		assertThat(balance(world, item)).isEqualTo(new Figures(10, 0));
		assertThat(movementTotal(world, item, "RELEASE")).isEqualTo(5);
		assertThat(act(SALES, toCancel.id(), "cancel", "again").code()).isEqualTo("ILLEGAL_TRANSITION");

		// Once something has shipped the order cannot be cancelled, only closed.
		Reply toClose = submitted(world, item, 5);
		assertThat(ship(WAREHOUSE, toClose.id(), UUID.randomUUID(), lineId(toClose, item), 2).status()).isEqualTo(201);
		Reply refused = act(SALES, toClose.id(), "cancel", "too late");
		assertThat(refused.status()).isEqualTo(409);
		assertThat(refused.code()).isEqualTo("ILLEGAL_TRANSITION");
		assertThat(balance(world, item)).isEqualTo(new Figures(8, 3));
		Reply closed = act(SALES, toClose.id(), "close", "rest no longer needed");
		assertThat(closed.text("status")).isEqualTo("CLOSED");
		assertThat(line(closed, item).get("shippedQty").asLong()).isEqualTo(2);
		assertThat(line(closed, item).get("reservedQty").asLong()).isZero();
		assertThat(line(closed, item).get("backorderedQty").asLong()).isZero();
		assertThat(balance(world, item)).isEqualTo(new Figures(8, 0));
		assertThat(movementTotal(world, item, "RELEASE")).isEqualTo(8);
		assertThat(ship(WAREHOUSE, toClose.id(), UUID.randomUUID(), lineId(toClose, item), 1).code()).isEqualTo("ILLEGAL_TRANSITION");
		assertThat(call("POST", "/api/orders/" + toClose.id() + "/allocate", login(SALES), null).code()).isEqualTo("ILLEGAL_TRANSITION");

		// A confirmed order that has not shipped cannot be closed, only cancelled; a draft can be cancelled too.
		Reply confirmed = submitted(world, item, 1);
		assertThat(act(SALES, confirmed.id(), "close", "wrong action").code()).isEqualTo("ILLEGAL_TRANSITION");
		Reply draft = createOrder(SALES, world, item, 1);
		assertThat(act(SALES, draft.id(), "cancel", "entered twice").text("status")).isEqualTo("CANCELLED");

		// Cancelled orders are still there, with their history; there is no way to delete one.
		assertThat(order(toCancel.id()).status()).isEqualTo(200);
		assertThat(call("DELETE", "/api/orders/" + toCancel.id(), login(ADMIN), null).status()).isEqualTo(405);
		assertThatThrownBy(() -> asAdmin(() -> jdbc.update("DELETE FROM sales_orders WHERE id = ?", toCancel.id())))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
		JsonNode last = call("GET", "/api/orders/" + toCancel.id() + "/timeline", login(ADMIN), null).body().get(3);
		assertThat(last.get("action").asString()).isEqualTo("ORDER_CANCELLED");
		assertThat(last.get("fromStatus").asString()).isEqualTo("CONFIRMED");
		assertThat(last.get("reason").asString()).isEqualTo("customer withdrew");
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void aReturnPutsGoodsBackOnHandAndCannotExceedWhatShipped() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 5);
		Reply order = submitted(world, item, 5);
		Reply shipment = ship(WAREHOUSE, order.id(), UUID.randomUUID(), lineId(order, item), 5);
		UUID shipmentLine = UUID.fromString(shipment.body().get("lines").get(0).get("id").asString());
		assertThat(balance(world, item)).isEqualTo(new Figures(0, 0));

		assertThat(returnGoods(SALES, shipment.id(), UUID.randomUUID(), shipmentLine, 1).status()).isEqualTo(403);
		UUID key = UUID.randomUUID();
		Reply first = returnGoods(WAREHOUSE, shipment.id(), key, shipmentLine, 2);
		assertThat(first.status()).isEqualTo(201);
		assertThat(first.text("returnNo")).matches("NURI-RT-\\d{4}-\\d{6}");
		assertThat(returnGoods(WAREHOUSE, shipment.id(), key, shipmentLine, 2).status()).as("same key, same return").isEqualTo(200);
		assertThat(balance(world, item)).isEqualTo(new Figures(2, 0));

		Reply tooMany = returnGoods(WAREHOUSE, shipment.id(), UUID.randomUUID(), shipmentLine, 4);
		assertThat(tooMany.status()).isEqualTo(409);
		assertThat(tooMany.code()).isEqualTo("RETURN_EXCEEDS_SHIPPED");
		assertThat(returnGoods(WAREHOUSE, shipment.id(), UUID.randomUUID(), shipmentLine, 3).status()).isEqualTo(201);
		assertThat(returnGoods(WAREHOUSE, shipment.id(), UUID.randomUUID(), shipmentLine, 1).code()).isEqualTo("RETURN_EXCEEDS_SHIPPED");
		assertThat(balance(world, item)).isEqualTo(new Figures(5, 0));
		assertThat(movementTotal(world, item, "RETURN")).isEqualTo(5);

		// The order keeps its status and amounts; the shipment still says what it shipped.
		Reply after = order(order.id());
		assertThat(after.text("status")).isEqualTo("SHIPPED");
		assertThat(line(after, item).get("shippedQty").asLong()).isEqualTo(5);
		assertThat(line(after, item).get("returnedQty").asLong()).isEqualTo(5);
		assertThat(after.body().get("total").asLong()).isEqualTo(order.body().get("total").asLong());
		JsonNode posted = call("GET", "/api/orders/" + order.id() + "/shipments", login(SALES), null).body().get(0).get("lines").get(0);
		assertThat(posted.get("quantity").asLong()).isEqualTo(5);
		assertThat(posted.get("returnedQty").asLong()).isEqualTo(5);
		assertThat(call("GET", "/api/orders/" + order.id() + "/returns", login(SALES), null).body()).hasSize(2);
		JsonNode timeline = call("GET", "/api/orders/" + order.id() + "/timeline", login(SALES), null).body();
		JsonNode returned = timeline.get(timeline.size() - 1);
		assertThat(returned.get("action").asString()).isEqualTo("ORDER_RETURNED");
		assertThat(returned.get("document").get("type").asString()).isEqualTo("RETURN");
		assertThat(returned.get("reason").asString()).isEqualTo("damaged in transit");
	}

	// --- Refusals -----------------------------------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void illegalTransitionsStaleVersionsAndMalformedOrdersAreRefused() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		UUID other = newItem(1_000);
		receive(world, item, 3);
		String sales = login(SALES);

		Reply draft = createOrder(SALES, world, item, 2);
		UUID draftLine = lineId(draft, item);
		assertThat(ship(WAREHOUSE, draft.id(), UUID.randomUUID(), draftLine, 1).code()).isEqualTo("ILLEGAL_TRANSITION");
		assertThat(act(ACCOUNTING, draft.id(), "approve", null).code()).isEqualTo("ILLEGAL_TRANSITION");
		assertThat(call("POST", "/api/orders/" + draft.id() + "/allocate", sales, null).code()).isEqualTo("ILLEGAL_TRANSITION");
		assertThat(balance(world, item)).isEqualTo(new Figures(3, 0));

		// Two people edit the same draft: the second save is refused and changes nothing.
		assertThat(call("PUT", "/api/orders/" + draft.id(), sales, orderBody(world, 0, item, 3)).status()).isEqualTo(200);
		Reply staleEdit = call("PUT", "/api/orders/" + draft.id(), sales, orderBody(world, 0, item, 99));
		assertThat(staleEdit.status()).isEqualTo(409);
		assertThat(staleEdit.code()).isEqualTo("STALE_VERSION");
		assertThat(line(order(draft.id()), item).get("quantity").asLong()).isEqualTo(3);
		assertThat(call("POST", "/api/orders/" + draft.id() + "/submit", sales, "{\"version\":0}").code()).isEqualTo("STALE_VERSION");

		Reply confirmed = act(SALES, draft.id(), "submit", null);
		assertThat(confirmed.text("status")).isEqualTo("CONFIRMED");
		Reply edit = call("PUT", "/api/orders/" + draft.id(), sales, orderBody(world, confirmed.body().get("version").asInt(), item, 1));
		assertThat(edit.status()).isEqualTo(409);
		assertThat(edit.code()).isEqualTo("ORDER_NOT_DRAFT");
		assertThat(act(SALES, draft.id(), "submit", null).code()).isEqualTo("ILLEGAL_TRANSITION");
		assertThat(act(ACCOUNTING, draft.id(), "reject", "not pending").code()).isEqualTo("ILLEGAL_TRANSITION");

		// Shipping is limited to what the line has reserved, and to lines of this order.
		UUID confirmedLine = lineId(confirmed, item);
		Reply tooMuch = ship(WAREHOUSE, draft.id(), UUID.randomUUID(), confirmedLine, 4);
		assertThat(tooMuch.status()).isEqualTo(409);
		assertThat(tooMuch.code()).isEqualTo("INSUFFICIENT_RESERVATION");
		UUID foreignLine = lineId(createOrder(SALES, world, other, 1), other);
		assertThat(ship(WAREHOUSE, draft.id(), UUID.randomUUID(), foreignLine, 1).status()).isEqualTo(404);
		assertThat(ship(WAREHOUSE, draft.id(), UUID.randomUUID(), confirmedLine, 1, confirmedLine, 1).status()).isEqualTo(400);
		assertThat(balance(world, item)).isEqualTo(new Figures(3, 3));
		assertThat(order(draft.id()).text("status")).isEqualTo("CONFIRMED");

		// Malformed orders.
		assertThat(call("POST", "/api/orders", sales, orderBody(world, null)).status()).as("no lines").isEqualTo(400);
		assertThat(call("POST", "/api/orders", sales, orderBody(world, null, item, 0)).status()).as("zero quantity").isEqualTo(400);
		assertThat(call("POST", "/api/orders", sales, orderBody(world, null, item, 1, item, 2)).status()).as("item twice").isEqualTo(400);
		Reply unknownCustomer = call("POST", "/api/orders", sales, orderBody(new World(UUID.randomUUID(), world.warehouseId()), null, item, 1));
		assertThat(unknownCustomer.status()).isEqualTo(404);
		assertThat(unknownCustomer.code()).isEqualTo("CUSTOMER_NOT_FOUND");
		assertThat(call("GET", "/api/orders/" + UUID.randomUUID(), sales, null).status()).isEqualTo(404);
		assertThat(call("GET", "/api/orders?status=NOPE", sales, null).status()).isEqualTo(400);
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void dutiesAreSplitBetweenSalesApproversAndTheWarehouse() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 2);
		String body = orderBody(world, null, item, 1);
		assertThat(call("POST", "/api/orders", login(WAREHOUSE), body).status()).isEqualTo(403);
		assertThat(call("POST", "/api/orders", login(ACCOUNTING), body).status()).isEqualTo(403);

		Reply order = submitted(world, item, 1);
		UUID lineId = lineId(order, item);
		assertThat(ship(SALES, order.id(), UUID.randomUUID(), lineId, 1).status()).isEqualTo(403);
		assertThat(ship(ACCOUNTING, order.id(), UUID.randomUUID(), lineId, 1).status()).isEqualTo(403);
		assertThat(act(WAREHOUSE, order.id(), "cancel", "not mine").status()).isEqualTo(403);
		assertThat(act(ACCOUNTING, order.id(), "cancel", "not mine").status()).isEqualTo(403);
		assertThat(act(WAREHOUSE, order.id(), "approve", null).status()).isEqualTo(403);
		assertThat(call("POST", "/api/orders/" + order.id() + "/allocate", login(ACCOUNTING), null).status()).isEqualTo(403);
		assertThat(order(order.id()).text("status")).isEqualTo("CONFIRMED");

		// Everyone in the tenant can read orders, their shipments and their timeline.
		for (String email : List.of(SALES, WAREHOUSE, ACCOUNTING)) {
			assertThat(call("GET", "/api/orders/" + order.id(), login(email), null).status()).as(email).isEqualTo(200);
			assertThat(call("GET", "/api/orders?limit=1", login(email), null).status()).as(email).isEqualTo(200);
			assertThat(call("GET", "/api/orders/" + order.id() + "/timeline", login(email), null).status()).as(email).isEqualTo(200);
		}
		assertThat(call("GET", "/api/orders", null, null).status()).isEqualTo(401);
	}

	// --- Tenant isolation and immutability ----------------------------------------------------

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void ordersShipmentsAndReturnsCannotCrossTenants() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		receive(world, item, 4);
		Reply order = submitted(world, item, 4);
		UUID lineId = lineId(order, item);
		Reply shipment = ship(WAREHOUSE, order.id(), UUID.randomUUID(), lineId, 2);
		UUID shipmentLine = UUID.fromString(shipment.body().get("lines").get(0).get("id").asString());

		// To the other tenant none of it exists, whatever the endpoint.
		String other = login(OTHER_ADMIN);
		for (String path : List.of("", "/timeline", "/shipments", "/returns")) {
			assertThat(call("GET", "/api/orders/" + order.id() + path, other, null).status()).as(path).isEqualTo(404);
		}
		int version = order(order.id()).body().get("version").asInt();
		for (String action : List.of("submit", "approve", "reject", "cancel", "close")) {
			assertThat(call("POST", "/api/orders/" + order.id() + "/" + action, other,
					"{\"version\":" + version + ",\"reason\":\"x\"}").status()).as(action).isEqualTo(404);
		}
		assertThat(call("POST", "/api/orders/" + order.id() + "/allocate", other, null).status()).isEqualTo(404);
		assertThat(call("PUT", "/api/orders/" + order.id(), other, orderBody(world, version, item, 1)).status()).isEqualTo(404);
		assertThat(ship(OTHER_ADMIN, order.id(), UUID.randomUUID(), lineId, 1).status()).isEqualTo(404);
		assertThat(returnGoods(OTHER_ADMIN, shipment.id(), UUID.randomUUID(), shipmentLine, 1).status()).isEqualTo(404);
		Reply foreignMasterData = call("POST", "/api/orders", other, orderBody(world, null, item, 1));
		assertThat(foreignMasterData.status()).isEqualTo(404);
		assertThat(foreignMasterData.code()).isEqualTo("CUSTOMER_NOT_FOUND");
		for (JsonNode summary : call("GET", "/api/orders?limit=200", other, null).body().get("items")) {
			assertThat(summary.get("orderNo").asString()).doesNotStartWith("NURI-");
		}
		assertThat(order(order.id()).body().get("version").asInt()).as("nothing changed").isEqualTo(version);
		assertThat(balance(world, item)).isEqualTo(new Figures(2, 2));

		// Without a scope the new tables are empty.
		for (String table : List.of("document_sequences", "sales_orders", "sales_order_lines", "shipments", "shipment_lines",
				"sales_returns", "sales_return_lines")) {
			assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
			Integer inTransaction = transactions.execute(status -> jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class));
			assertThat(inTransaction).as(table + " in a transaction").isZero();
		}

		// SQL written by hand inside the other tenant sees nothing and can attach nothing.
		UUID otherAdminId = userId(OTHER_ADMIN);
		UUID otherCustomer = scoped(MOA, OTHER_ADMIN, () -> jdbc.queryForObject("SELECT id FROM customers WHERE code = 'C-0001'", UUID.class));
		UUID otherWarehouse = scoped(MOA, OTHER_ADMIN, () -> jdbc.queryForObject("SELECT id FROM warehouses WHERE code = 'WH-MAIN'", UUID.class));
		assertThat(scoped(MOA, OTHER_ADMIN, () -> jdbc.queryForObject("SELECT count(*) FROM sales_orders WHERE id = ?", Integer.class, order.id()))).isZero();
		assertThat(scoped(MOA, OTHER_ADMIN, () -> jdbc.update("UPDATE sales_orders SET note = 'hijacked' WHERE id = ?", order.id()))).isZero();
		assertThat(scoped(MOA, OTHER_ADMIN, () -> jdbc.update("UPDATE sales_order_lines SET shipped_qty = 0 WHERE order_id = ?", order.id()))).isZero();
		String insertOrder = """
				INSERT INTO sales_orders (tenant_id, order_no, customer_id, warehouse_id, currency, tax_rate_bps, subtotal, tax, total, created_by)
				VALUES (?, ?, ?, ?, 'KRW', 1000, 0, 0, 0, ?)""";
		assertThatThrownBy(() -> scoped(MOA, OTHER_ADMIN, () -> jdbc.update(insertOrder, NURI, unique("X"), world.customerId(), world.warehouseId(), otherAdminId)))
				.as("a row under another tenant's id")
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		assertThatThrownBy(() -> scoped(MOA, OTHER_ADMIN, () -> jdbc.update(insertOrder, MOA, unique("X"), world.customerId(), otherWarehouse, otherAdminId)))
				.as("an own order for another tenant's customer")
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("foreign key");
		assertThatThrownBy(() -> scoped(MOA, OTHER_ADMIN, () -> jdbc.update(insertOrder, MOA, unique("X"), otherCustomer, otherWarehouse, userId(ADMIN))))
				.as("an order in someone else's name")
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		assertThatThrownBy(() -> scoped(MOA, OTHER_ADMIN, () -> jdbc.update("""
				INSERT INTO shipments (tenant_id, shipment_no, order_id, idempotency_key, request_hash, created_by)
				VALUES (?, ?, ?, gen_random_uuid(), 'forged', ?)""", MOA, unique("X"), order.id(), otherAdminId)))
				.as("an own shipment for another tenant's order")
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("foreign key");
	}

	@Test
	@ResourceLock(value = TENANT_ORDERS, mode = ResourceAccessMode.READ)
	void postedDocumentsAndConfirmedOrderLinesCannotBeRewrittenByTheApplication() {
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		UUID other = newItem(1_000);
		receive(world, item, 3);
		Reply order = submitted(world, item, 3);
		Reply shipment = ship(WAREHOUSE, order.id(), UUID.randomUUID(), lineId(order, item), 3);
		UUID shipmentLine = UUID.fromString(shipment.body().get("lines").get(0).get("id").asString());
		assertThat(returnGoods(WAREHOUSE, shipment.id(), UUID.randomUUID(), shipmentLine, 1).status()).isEqualTo(201);

		for (String statement : List.of(
				"UPDATE shipments SET order_id = order_id",
				"DELETE FROM shipments",
				"UPDATE shipment_lines SET quantity = 1",
				"DELETE FROM shipment_lines",
				"UPDATE sales_returns SET reason = 'x'",
				"DELETE FROM sales_returns",
				"UPDATE sales_return_lines SET quantity = 1",
				"DELETE FROM sales_return_lines",
				"DELETE FROM sales_orders",
				"UPDATE sales_orders SET order_no = 'X'",
				"UPDATE sales_orders SET created_by = created_by",
				"UPDATE sales_order_lines SET quantity = 1",
				"UPDATE sales_order_lines SET unit_price = 1",
				"DELETE FROM document_sequences")) {
			assertThatThrownBy(() -> asAdmin(() -> jdbc.update(statement))).as(statement)
					.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
		}

		// Lines can be removed or added only while the order is a draft; the policy decides, not the code.
		assertThat(asAdmin(() -> jdbc.update("DELETE FROM sales_order_lines WHERE order_id = ?", order.id()))).isZero();
		assertThatThrownBy(() -> asAdmin(() -> jdbc.update("""
				INSERT INTO sales_order_lines (tenant_id, order_id, line_no, item_id, sku, item_name, unit, unit_price, quantity, line_total)
				VALUES (?, ?, 2, ?, 'X', 'x', 'EA', 1, 1, 1)""", NURI, order.id(), other)))
				.isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("row-level security");
		// The counters the application may change are bounded by the ordered quantity.
		for (String overshoot : List.of("shipped_qty = quantity + 1", "reserved_qty = 1", "returned_qty = shipped_qty + 1")) {
			assertThatThrownBy(() -> asAdmin(() -> jdbc.update("UPDATE sales_order_lines SET " + overshoot + " WHERE order_id = ?", order.id())))
					.as(overshoot).isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("check constraint");
		}
		Reply after = order(order.id());
		assertThat(after.body().get("lines")).hasSize(1);
		assertThat(line(after, item).get("shippedQty").asLong()).isEqualTo(3);
	}

	// --- Invariants over everything the suite has written -------------------------------------

	@Test
	void theLedgerExplainsEveryBalanceAndEveryOrderLineOfBothTenants() {
		for (String email : List.of(OTHER_ADMIN, ADMIN)) {
			UUID tenantId = email.equals(ADMIN) ? NURI : MOA;
			// One statement, so one snapshot: the figures are compared as of the same instant.
			Integer balanceMismatches = scoped(tenantId, email, () -> jdbc.queryForObject("""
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
			assertThat(balanceMismatches).as("balances against the ledger, " + email).isZero();

			// Per item and warehouse: what order lines say was shipped, returned and is still reserved
			// is exactly what the ledger recorded for orders.
			Integer lineMismatches = scoped(tenantId, email, () -> jdbc.queryForObject("""
					SELECT count(*)
					FROM (
					    SELECT l.item_id, o.warehouse_id, sum(l.shipped_qty) AS shipped, sum(l.returned_qty) AS returned,
					           sum(l.reserved_qty) AS reserved
					    FROM sales_order_lines l JOIN sales_orders o ON o.id = l.order_id
					    GROUP BY l.item_id, o.warehouse_id
					) d
					FULL JOIN (
					    SELECT item_id, warehouse_id,
					           coalesce(sum(quantity) FILTER (WHERE type = 'SHIPMENT'), 0) AS shipped,
					           coalesce(sum(quantity) FILTER (WHERE type = 'RETURN'), 0) AS returned,
					           coalesce(sum(CASE type WHEN 'RESERVE' THEN quantity WHEN 'RELEASE' THEN -quantity
					                             WHEN 'SHIPMENT' THEN -quantity ELSE 0 END)
					                    FILTER (WHERE reference_type IN ('SALES_ORDER', 'SHIPMENT')), 0) AS reserved
					    FROM stock_movements
					    WHERE reference_type IN ('SALES_ORDER', 'SHIPMENT', 'SALES_RETURN')
					    GROUP BY item_id, warehouse_id
					) m USING (item_id, warehouse_id)
					WHERE coalesce(d.shipped, 0) <> coalesce(m.shipped, 0) OR coalesce(d.returned, 0) <> coalesce(m.returned, 0)
					   OR coalesce(d.reserved, 0) <> coalesce(m.reserved, 0)""", Integer.class));
			assertThat(lineMismatches).as("order lines against the ledger, " + email).isZero();

			Integer brokenLines = scoped(tenantId, email, () -> jdbc.queryForObject("""
					SELECT count(*) FROM sales_order_lines l JOIN sales_orders o ON o.id = l.order_id
					WHERE l.reserved_qty + l.shipped_qty > l.quantity OR l.returned_qty > l.shipped_qty
					   OR (o.status IN ('DRAFT', 'PENDING_APPROVAL', 'CANCELLED', 'CLOSED', 'SHIPPED') AND l.reserved_qty <> 0)
					   OR (o.status = 'SHIPPED' AND l.shipped_qty <> l.quantity)
					   OR (o.status IN ('DRAFT', 'PENDING_APPROVAL', 'CONFIRMED', 'CANCELLED') AND l.shipped_qty <> 0)""",
					Integer.class));
			assertThat(brokenLines).as("order lines against their order's status, " + email).isZero();

			// Shipment documents add up to the lines' shipped quantities, return documents to the returned ones.
			Integer documentMismatches = scoped(tenantId, email, () -> jdbc.queryForObject("""
					SELECT count(*) FROM sales_order_lines l
					WHERE l.shipped_qty <> (SELECT coalesce(sum(sl.quantity), 0) FROM shipment_lines sl WHERE sl.order_line_id = l.id)
					   OR l.returned_qty <> (SELECT coalesce(sum(rl.quantity), 0) FROM sales_return_lines rl
					                         JOIN shipment_lines sl ON sl.id = rl.shipment_line_id WHERE sl.order_line_id = l.id)""",
					Integer.class));
			assertThat(documentMismatches).as("documents against order lines, " + email).isZero();

			// No number of any series is missing or used twice.
			Integer gaps = scoped(tenantId, email, () -> jdbc.queryForObject("""
					SELECT count(*) FROM (
					    SELECT s.doc_type, s.year, s.last_value,
					           (SELECT count(*) FROM (
					                SELECT order_no AS no FROM sales_orders UNION ALL
					                SELECT shipment_no FROM shipments UNION ALL
					                SELECT return_no FROM sales_returns UNION ALL
					                SELECT invoice_no FROM invoices UNION ALL
					                SELECT credit_no FROM credit_notes UNION ALL
					                SELECT receipt_no FROM receipts) d
					            WHERE d.no LIKE '%-' || s.doc_type || '-' || s.year || '-%') AS documents
					    FROM document_sequences s) t
					WHERE t.last_value <> t.documents""", Integer.class));
			assertThat(gaps).as("document series without gaps, " + email).isZero();
		}
	}

	@Test
	void urlEncodedCursorsPageThroughOrders() {
		String sales = login(SALES);
		World world = newWorld(AMPLE_CREDIT);
		UUID item = newItem(1_000);
		UUID older = createOrder(SALES, world, item, 1).id();
		UUID newer = createOrder(SALES, world, item, 1).id();
		// Walk from the newest order until both are found; the newer one must come first.
		List<String> seen = new ArrayList<>();
		String cursor = null;
		for (int page = 0; page < 50 && !seen.contains(older.toString()); page++) {
			JsonNode body = call("GET", "/api/orders?limit=20" + (cursor == null ? "" : "&after=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8)),
					sales, null).body();
			body.get("items").forEach(row -> seen.add(row.get("id").asString()));
			cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
			if (cursor == null) {
				break;
			}
		}
		assertThat(seen).doesNotHaveDuplicates().contains(older.toString(), newer.toString());
		assertThat(seen.indexOf(newer.toString())).isLessThan(seen.indexOf(older.toString()));
		assertThat(call("GET", "/api/orders?after=garbage", sales, null).status()).isEqualTo(400);
	}
}
