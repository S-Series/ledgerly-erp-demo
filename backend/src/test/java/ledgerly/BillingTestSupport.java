package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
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
import ledgerly.bank.BankEventWorker;
import ledgerly.bank.BankSettings;
import ledgerly.bank.BankSignature;
import ledgerly.platform.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the billing tests share: tenants of their own, HTTP calls, the path from an order to a
 * shipped order, signed bank notifications, and running requests at the same instant.
 *
 * <p>Each test class works in a tenant it creates for itself, and a test that closes a period
 * creates one more just for that, because a closed month stays closed and would otherwise stop
 * every other test that posts today. Tenants are created through the schema owner's connection,
 * the way a migration or an onboarding job would; everything after that goes through the HTTP API
 * or the application's own database role.
 */
abstract class BillingTestSupport {
	static final UUID MOA = UUID.fromString("11111111-1111-4111-8111-111111111111");
	static final UUID NURI = UUID.fromString("22222222-2222-4222-8222-222222222222");
	static final String PASSWORD = "demo1234";
	static final String SOURCE = "MOCKBANK";
	static final int RACERS = 20;
	static final long AMPLE = 1_000_000_000_000L;
	static final Map<String, String> COOKIES = new ConcurrentHashMap<>();
	static final Map<String, UUID> USER_IDS = new ConcurrentHashMap<>();
	private static final Object OWNER_LOCK = new Object();
	private static JdbcTemplate owner;

	@Value("${local.server.port}") int port;
	@Value("${spring.flyway.url}") String ownerUrl;
	@Value("${spring.flyway.user}") String ownerUser;
	@Value("${spring.flyway.password}") String ownerPassword;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate transactions;
	@Autowired JsonMapper json;
	@Autowired BankEventWorker worker;
	@Autowired BankSettings settings;
	final HttpClient http = HttpClient.newHttpClient();

	@AfterEach
	void clearScope() {
		TenantContext.clear();
	}

	record Reply(int status, JsonNode body) {
		String code() {
			return body.get("code").asString();
		}

		String text(String field) {
			return body.get(field).asString();
		}

		long number(String field) {
			return body.get(field).asLong();
		}

		UUID id() {
			return UUID.fromString(text("id"));
		}
	}

	/** A tenant with one account per role and one bank account. */
	record Tenant(UUID id, String admin, String sales, String warehouse, String accounting, String accountNo) {}

	/** One customer and one warehouse of one test. */
	record World(Tenant tenant, UUID customerId, UUID warehouseId) {}

	// --- Database access ----------------------------------------------------------------------

	/** Runs as the schema owner, on one shared connection. Only for setting tenants up and for checks across tenants. */
	<T> T asOwner(java.util.function.Function<JdbcTemplate, T> work) {
		synchronized (OWNER_LOCK) {
			if (owner == null) {
				owner = new JdbcTemplate(new SingleConnectionDataSource(ownerUrl, ownerUser, ownerPassword, true));
			}
			return work.apply(owner);
		}
	}

	Tenant newTenant() {
		UUID id = UUID.randomUUID();
		String tag = id.toString().substring(0, 8);
		String accountNo = "9" + String.format("%011d", Math.floorMod(id.getLeastSignificantBits(), 100_000_000_000L));
		asOwner(db -> {
			db.execute("""
					INSERT INTO tenants (id, slug, name, plan, document_prefix, order_approval_limit)
					VALUES ('%1$s', 't-%2$s', 'Test %2$s', 'GROWTH', 'T%3$s', 1000000000000);
					WITH u AS (
					    INSERT INTO app_users (email, display_name, password_hash)
					    SELECT r || '@t-%2$s.example', 'Test ' || r, crypt('%4$s', gen_salt('bf', 4))
					    FROM unnest(ARRAY['admin', 'sales', 'warehouse', 'accounting']) r RETURNING id, email)
					INSERT INTO memberships (tenant_id, user_id, role)
					SELECT '%1$s', id, upper(split_part(email, '@', 1)) FROM u;
					INSERT INTO accounts (tenant_id, code, name, type, normal_side)
					SELECT '%1$s', code, name, type, normal_side FROM accounts WHERE tenant_id = '%5$s';
					INSERT INTO bank_accounts (tenant_id, account_no, bank_name) VALUES ('%1$s', '%6$s', 'Test bank');
					""".formatted(id, tag, tag.substring(0, 5).toUpperCase(), PASSWORD, NURI, accountNo));
			return null;
		});
		String domain = "@t-" + tag + ".example";
		return new Tenant(id, "admin" + domain, "sales" + domain, "warehouse" + domain, "accounting" + domain, accountNo);
	}

	/** Runs as the application's own role, inside one transaction scoped to the tenant's admin. */
	<T> T scoped(UUID tenantId, String email, Supplier<T> work) {
		UUID userId = userId(email);
		TenantContext.set(tenantId, userId);
		try {
			return transactions.execute(status -> work.get());
		} finally {
			TenantContext.clear();
		}
	}

	<T> T scoped(Tenant tenant, Supplier<T> work) {
		return scoped(tenant.id(), tenant.admin(), work);
	}

	// --- HTTP ---------------------------------------------------------------------------------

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
			if (path.equals("/api/auth/login") && response.statusCode() == 200) {
				COOKIES.put(json.readTree(body).get("email").asString(),
						response.headers().firstValue("Set-Cookie").map(c -> c.substring(0, c.indexOf(';'))).orElseThrow());
			}
			return new Reply(response.statusCode(), response.body().isBlank() ? null : json.readTree(response.body()));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** One login per account for the whole run; sessions live in the database. */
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

	static String key() {
		return UUID.randomUUID().toString();
	}

	static String unique(String prefix) {
		return prefix + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
	}

	static Reply created(Reply reply) {
		assertThat(reply.status()).as(String.valueOf(reply.body())).isEqualTo(201);
		return reply;
	}

	static Reply ok(Reply reply) {
		assertThat(reply.status()).as(String.valueOf(reply.body())).isEqualTo(200);
		return reply;
	}

	static void refused(Reply reply, int status, String code) {
		assertThat(reply.status()).as(String.valueOf(reply.body())).isEqualTo(status);
		assertThat(reply.code()).isEqualTo(code);
	}

	// --- From master data to a shipped order ---------------------------------------------------

	World newWorld(Tenant tenant, long creditLimit) {
		String admin = login(tenant.admin());
		Reply warehouse = created(call("POST", "/api/warehouses", admin,
				"{\"code\":\"" + unique("BW") + "\",\"name\":\"Billing test warehouse\"}"));
		Reply customer = created(call("POST", "/api/customers", admin,
				"{\"code\":\"" + unique("BC") + "\",\"name\":\"Billing test customer\",\"creditLimit\":" + creditLimit + "}"));
		return new World(tenant, customer.id(), warehouse.id());
	}

	World newWorld(Tenant tenant) {
		return newWorld(tenant, AMPLE);
	}

	UUID newCustomer(Tenant tenant) {
		return created(call("POST", "/api/customers", login(tenant.admin()),
				"{\"code\":\"" + unique("BC") + "\",\"name\":\"Billing test customer\",\"creditLimit\":" + AMPLE + "}")).id();
	}

	UUID newItem(Tenant tenant, long unitPrice) {
		return created(call("POST", "/api/items", login(tenant.admin()),
				"{\"sku\":\"" + unique("BI") + "\",\"name\":\"Billing test item\",\"unit\":\"EA\",\"unitPrice\":" + unitPrice + "}")).id();
	}

	void receive(World world, UUID itemId, long quantity) {
		created(call("POST", "/api/inventory/receipts", login(world.tenant().admin()),
				"{\"itemId\":\"" + itemId + "\",\"warehouseId\":\"" + world.warehouseId() + "\",\"quantity\":" + quantity + "}",
				"Idempotency-Key", key()));
	}

	Reply order(World world, UUID orderId) {
		return ok(call("GET", "/api/orders/" + orderId, login(world.tenant().admin()), null));
	}

	/** Creates an order for one item as sales and submits it; the reply is the order after submission. */
	Reply submittedOrder(World world, UUID itemId, long quantity) {
		String sales = login(world.tenant().sales());
		Reply created = created(call("POST", "/api/orders", sales, "{\"customerId\":\"" + world.customerId() + "\",\"warehouseId\":\""
				+ world.warehouseId() + "\",\"lines\":[{\"itemId\":\"" + itemId + "\",\"quantity\":" + quantity + "}]}"));
		return ok(call("POST", "/api/orders/" + created.id() + "/submit", sales, "{\"version\":" + created.number("version") + "}"));
	}

	/** Ships {@code quantity} of the order's only line and returns the shipment. */
	Reply ship(World world, UUID orderId, long quantity) {
		String lineId = order(world, orderId).body().get("lines").get(0).get("id").asString();
		return created(call("POST", "/api/orders/" + orderId + "/shipments", login(world.tenant().warehouse()),
				"{\"lines\":[{\"lineId\":\"" + lineId + "\",\"quantity\":" + quantity + "}]}", "Idempotency-Key", key()));
	}

	/** Receives stock, places a confirmed order for it and ships all of it. Returns the order id. */
	UUID shippedOrder(World world, UUID itemId, long quantity) {
		receive(world, itemId, quantity);
		return shipOrder(world, itemId, quantity);
	}

	/** Places a confirmed order against stock that is already there and ships all of it. */
	UUID shipOrder(World world, UUID itemId, long quantity) {
		Reply order = submittedOrder(world, itemId, quantity);
		assertThat(order.text("status")).isEqualTo("CONFIRMED");
		ship(world, order.id(), quantity);
		return order.id();
	}

	/** Returns {@code quantity} of the first line of a shipment. */
	Reply returnGoods(World world, Reply shipment, long quantity, String key) {
		return call("POST", "/api/shipments/" + shipment.id() + "/returns", login(world.tenant().warehouse()),
				"{\"reason\":\"damaged in transit\",\"lines\":[{\"lineId\":\"" + shipment.body().get("lines").get(0).get("id").asString()
						+ "\",\"quantity\":" + quantity + "}]}", "Idempotency-Key", key);
	}

	// --- Billing ------------------------------------------------------------------------------

	Reply invoice(World world, UUID orderId, String key, LocalDate date) {
		return call("POST", "/api/orders/" + orderId + "/invoices", login(world.tenant().accounting()),
				date == null ? null : "{\"invoiceDate\":\"" + date + "\"}", "Idempotency-Key", key);
	}

	Reply invoice(World world, UUID orderId) {
		return created(invoice(world, orderId, key(), null));
	}

	Reply invoiceById(Tenant tenant, UUID invoiceId) {
		return ok(call("GET", "/api/invoices/" + invoiceId, login(tenant.accounting()), null));
	}

	Reply receipt(Tenant tenant, UUID receiptId) {
		return ok(call("GET", "/api/receipts/" + receiptId, login(tenant.accounting()), null));
	}

	Reply apply(Tenant tenant, UUID receiptId, UUID invoiceId, long amount, String key) {
		return call("POST", "/api/receipts/" + receiptId + "/applications", login(tenant.accounting()),
				"{\"invoiceId\":\"" + invoiceId + "\",\"amount\":" + amount + "}", "Idempotency-Key", key);
	}

	/** The journal entries posted for one source document, oldest first. */
	List<JsonNode> entries(Tenant tenant, String sourceType, String sourceId) {
		Reply reply = ok(call("GET", "/api/ledger/entries?limit=200&sourceType=" + sourceType + "&sourceId=" + sourceId,
				login(tenant.accounting()), null));
		List<JsonNode> entries = new ArrayList<>();
		reply.body().get("items").forEach(entries::add);
		java.util.Collections.reverse(entries);
		return entries;
	}

	/** Debit minus credit of one account within one entry. */
	static long movement(JsonNode entry, String account) {
		long sum = 0;
		for (JsonNode line : entry.get("lines")) {
			if (line.get("accountCode").asString().equals(account)) {
				sum += line.get("debit").asLong() - line.get("credit").asLong();
			}
		}
		return sum;
	}

	static void assertBalanced(List<JsonNode> entries) {
		for (JsonNode entry : entries) {
			long debit = 0;
			long credit = 0;
			for (JsonNode line : entry.get("lines")) {
				debit += line.get("debit").asLong();
				credit += line.get("credit").asLong();
			}
			assertThat(debit).as("entry %s", entry.get("id")).isEqualTo(credit).isPositive();
		}
	}

	void assertReconciled(Tenant tenant) {
		Reply reply = ok(call("GET", "/api/ledger/reconciliation", login(tenant.accounting()), null));
		assertThat(reply.body().get("balanced").asBoolean()).as(String.valueOf(reply.body())).isTrue();
		for (JsonNode check : reply.body().get("checks")) {
			assertThat(check.get("difference").asLong()).as(check.get("name").asString()).isZero();
		}
	}

	// --- Bank notifications -------------------------------------------------------------------

	static String depositBody(String eventId, String accountNo, long amount, String memo, LocalDate valueDate) {
		return "{\"eventId\":\"" + eventId + "\",\"accountNo\":\"" + accountNo + "\",\"amount\":" + amount
				+ ",\"currency\":\"KRW\",\"valueDate\":\"" + valueDate + "\",\"payerName\":\"Test payer\",\"memo\":"
				+ (memo == null ? "null" : "\"" + memo + "\"") + "}";
	}

	/** Delivers a notification the way the bank would: signed now, with the real secret. */
	Reply notify(String body) {
		String timestamp = String.valueOf(Instant.now().getEpochSecond());
		return notify(body, timestamp, BankSignature.sign(settings.secret().orElseThrow(), timestamp, body.getBytes(StandardCharsets.UTF_8)));
	}

	Reply notify(String body, String timestamp, String signature) {
		List<String> headers = new ArrayList<>();
		if (timestamp != null) {
			headers.addAll(List.of(BankSignature.TIMESTAMP_HEADER, timestamp));
		}
		if (signature != null) {
			headers.addAll(List.of(BankSignature.SIGNATURE_HEADER, signature));
		}
		return call("POST", "/webhooks/bank", null, body, headers.toArray(String[]::new));
	}

	/** Reports a deposit dated today and returns its event id. Nothing is booked until a worker runs. */
	String deposit(Tenant tenant, long amount, String memo) {
		String eventId = unique("EV");
		Reply reply = ok(notify(depositBody(eventId, tenant.accountNo(), amount, memo, ledgerly.ledger.Ledger.today())));
		assertThat(reply.text("status")).isEqualTo("STORED");
		return eventId;
	}

	Map<String, Object> eventStatus(String eventId) {
		return jdbc.queryForList("SELECT * FROM bank_event_status(?, ?)", SOURCE, eventId).stream().findFirst().orElse(null);
	}

	/** Runs the worker until the event has reached an end state, and returns that state. */
	String awaitEvent(String eventId) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
		while (true) {
			worker.runOnce();
			String status = (String) eventStatus(eventId).get("status");
			if (!status.equals("RECEIVED") && !status.equals("PROCESSING")) {
				return status;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("bank event " + eventId + " is still " + status + ": " + eventStatus(eventId));
			}
			try {
				Thread.sleep(100);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}
	}

	/** Runs the worker until an attempt at the event has failed and been recorded, and returns the event's state. */
	Map<String, Object> awaitFailure(String eventId) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
		while (true) {
			worker.runOnce();
			Map<String, Object> status = eventStatus(eventId);
			if (status.get("last_error") != null) {
				return status;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("no failed attempt was recorded for bank event " + eventId + ": " + status);
			}
			try {
				Thread.sleep(100);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}
	}

	/** The receipts booked for an event id; there must never be more than one. */
	List<UUID> receiptIds(Tenant tenant, String eventId) {
		return scoped(tenant, () -> jdbc.queryForList("""
				SELECT r.id FROM receipts r JOIN bank_events e ON e.tenant_id = r.tenant_id AND e.id = r.bank_event_id
				WHERE e.event_id = ?""", UUID.class, eventId));
	}

	/** Reports a deposit, lets the worker book it and returns the receipt. */
	Reply bookedDeposit(Tenant tenant, long amount, String memo) {
		String eventId = deposit(tenant, amount, memo);
		assertThat(awaitEvent(eventId)).isEqualTo("PROCESSED");
		List<UUID> ids = receiptIds(tenant, eventId);
		assertThat(ids).hasSize(1);
		return receipt(tenant, ids.get(0));
	}

	// --- Concurrency --------------------------------------------------------------------------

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
				results.add(future.get(240, TimeUnit.SECONDS));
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

	static long count(List<Reply> replies, int status) {
		return replies.stream().filter(reply -> reply.status() == status).count();
	}

	static long count(List<Reply> replies, int status, String code) {
		return replies.stream().filter(reply -> reply.status() == status && reply.code().equals(code)).count();
	}
}
