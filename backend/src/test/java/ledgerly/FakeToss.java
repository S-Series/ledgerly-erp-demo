package ledgerly;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A stand-in for the Toss Payments core API, listening on a local port for the duration of the
 * tests. The application's real HTTP client talks to it, so the tests exercise the real request
 * building, authentication header, idempotency header and response parsing.
 *
 * <p>It implements what the Toss documentation states and the application relies on:
 * <ul>
 * <li>Basic authentication with the secret key as user name and an empty password (401
 * UNAUTHORIZED_KEY otherwise).
 * <li>{@code POST /v1/payments/confirm}: a payment the customer has authenticated (IN_PROGRESS)
 * becomes DONE; a second confirmation is ALREADY_PROCESSED_PAYMENT.
 * <li>{@code Idempotency-Key} on POST: the first request with a key executes, a repeat gets the
 * same answer without executing, and a repeat that arrives while the first is still running gets
 * 409 IDEMPOTENT_REQUEST_PROCESSING.
 * <li>{@code GET /v1/payments/{paymentKey}} and {@code GET /v1/payments/orders/{orderId}}.
 * <li>{@code POST /v1/payments/{paymentKey}/cancel} with an optional {@code cancelAmount}; every
 * cancel gets its own transaction key and the payment becomes PARTIAL_CANCELED or CANCELED.
 * <li>{@code GET /v1/settlements}.
 * </ul>
 * The payment window itself is not imitated: {@link #authenticate} stands for a customer who has
 * gone through it. Error codes for cases the documentation does not name are this fake's own.
 */
@Component
class FakeToss {
	static final class Payment {
		final String paymentKey = "tpk_" + UUID.randomUUID().toString().replace("-", "");
		final String orderId;
		final long total;
		long reportedTotal;
		long balance;
		String status = "IN_PROGRESS";
		String approvedAt;
		String lastTransactionKey = txKey();
		final List<Map<String, Object>> cancels = new ArrayList<>();
		final AtomicInteger confirmCalls = new AtomicInteger();
		final AtomicInteger confirmExecutions = new AtomicInteger();
		final AtomicInteger cancelExecutions = new AtomicInteger();
		final Set<String> idempotencyKeys = ConcurrentHashMap.newKeySet();
		/** REJECT (the card company says no) or DOWN (answers 500 without executing). */
		volatile String confirmFault;

		Payment(String orderId, long amount) {
			this.orderId = orderId;
			this.total = amount;
			this.reportedTotal = amount;
			this.balance = amount;
		}
	}

	private record Answer(int status, String body) {}

	private final HttpServer server;
	private final JsonMapper json;
	private final String expectedAuthorization;
	private final Map<String, Payment> byKey = new ConcurrentHashMap<>();
	private final Map<String, Payment> byOrder = new ConcurrentHashMap<>();
	private final Map<String, CompletableFuture<Answer>> idempotent = new ConcurrentHashMap<>();
	private final List<Map<String, Object>> settlements = new CopyOnWriteArrayList<>();
	final AtomicInteger unauthorized = new AtomicInteger();

	FakeToss(JsonMapper json, @Value("${ledgerly.toss.api-base-url}") String baseUrl,
			@Value("${ledgerly.toss.secret-key}") String secretKey) throws IOException {
		this.json = json;
		this.expectedAuthorization = "Basic " + Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", java.net.URI.create(baseUrl).getPort()), 200);
		server.createContext("/", this::handle);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "fake-toss");
			thread.setDaemon(true);
			return thread;
		}));
		server.start();
	}

	@PreDestroy
	void stop() {
		server.stop(0);
	}

	// --- What a test does to the fake ---------------------------------------------------------

	/** A customer went through the payment window for this order: the payment exists and waits to be confirmed. */
	Payment authenticate(String orderId, long amount) {
		Payment payment = new Payment(orderId, amount);
		byKey.put(payment.paymentKey, payment);
		byOrder.put(orderId, payment);
		return payment;
	}

	/** A cancel made somewhere else (the merchant console, say): the application only hears of it by webhook. */
	void cancelElsewhere(Payment payment, Long amount) {
		Answer answer = cancel(payment, "cancelled in the console", amount);
		if (answer.status() != 200) {
			throw new IllegalStateException(answer.body());
		}
	}

	/** The PAYMENT_STATUS_CHANGED notification Toss would send for the payment as it is now. */
	String webhook(Payment payment) {
		synchronized (payment) {
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("eventType", "PAYMENT_STATUS_CHANGED");
			body.put("createdAt", OffsetDateTime.now(ZoneOffset.ofHours(9)).toLocalDateTime().toString());
			body.put("data", view(payment));
			return json.writeValueAsString(body);
		}
	}

	void settle(Map<String, Object> row) {
		settlements.add(row);
	}

	static String txKey() {
		return "txk_" + UUID.randomUUID().toString().replace("-", "");
	}

	// --- HTTP ---------------------------------------------------------------------------------

	private void handle(HttpExchange exchange) throws IOException {
		Answer answer;
		try {
			answer = route(exchange);
		} catch (RuntimeException e) {
			answer = error(500, "FAILED_INTERNAL_SYSTEM_PROCESSING", String.valueOf(e));
		}
		byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(answer.status(), bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	private Answer route(HttpExchange exchange) throws IOException {
		String method = exchange.getRequestMethod();
		String path = exchange.getRequestURI().getPath();
		String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		if (!expectedAuthorization.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
			unauthorized.incrementAndGet();
			return error(401, "UNAUTHORIZED_KEY", "인증되지 않은 시크릿 키 혹은 클라이언트 키 입니다.");
		}
		String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
		if (method.equals("POST") && path.equals("/v1/payments/confirm")) {
			JsonNode request = json.readTree(body);
			Payment payment = byKey.get(request.path("paymentKey").asString(""));
			if (payment == null) {
				return error(404, "NOT_FOUND_PAYMENT", "존재하지 않는 결제 입니다.");
			}
			payment.confirmCalls.incrementAndGet();
			if (key != null) {
				payment.idempotencyKeys.add(key);
			}
			return once(key, () -> confirm(payment, request));
		}
		if (method.equals("POST") && path.startsWith("/v1/payments/") && path.endsWith("/cancel")) {
			Payment payment = byKey.get(path.substring("/v1/payments/".length(), path.length() - "/cancel".length()));
			if (payment == null) {
				return error(404, "NOT_FOUND_PAYMENT", "존재하지 않는 결제 입니다.");
			}
			JsonNode request = json.readTree(body);
			if (request.path("cancelReason").asString("").isBlank()) {
				return error(400, "INVALID_REQUEST", "cancelReason is required");
			}
			Long amount = request.has("cancelAmount") ? request.path("cancelAmount").asLong() : null;
			return once(key, () -> cancel(payment, request.path("cancelReason").asString(), amount));
		}
		if (method.equals("GET") && path.startsWith("/v1/payments/orders/")) {
			return found(byOrder.get(path.substring("/v1/payments/orders/".length())));
		}
		if (method.equals("GET") && path.startsWith("/v1/payments/")) {
			return found(byKey.get(path.substring("/v1/payments/".length())));
		}
		if (method.equals("GET") && path.equals("/v1/settlements")) {
			Map<String, String> query = new LinkedHashMap<>();
			for (String pair : exchange.getRequestURI().getQuery().split("&")) {
				query.put(pair.substring(0, pair.indexOf('=')), pair.substring(pair.indexOf('=') + 1));
			}
			LocalDate from = LocalDate.parse(query.get("startDate"));
			LocalDate to = LocalDate.parse(query.get("endDate"));
			if (!"1".equals(query.get("page"))) {
				return new Answer(200, "[]");
			}
			return new Answer(200, json.writeValueAsString(settlements.stream().filter(row -> {
				LocalDate sold = LocalDate.parse((String) row.get("soldDate"));
				return !sold.isBefore(from) && !sold.isAfter(to);
			}).toList()));
		}
		return error(404, "NOT_FOUND", "no such endpoint in the fake: " + method + " " + path);
	}

	/** The idempotency rule: one execution per key, the same answer for a repeat, 409 while the first is running. */
	private Answer once(String key, java.util.function.Supplier<Answer> work) {
		if (key == null) {
			return work.get();
		}
		CompletableFuture<Answer> mine = new CompletableFuture<>();
		CompletableFuture<Answer> earlier = idempotent.putIfAbsent(key, mine);
		if (earlier != null) {
			return earlier.isDone() ? earlier.join() : error(409, "IDEMPOTENT_REQUEST_PROCESSING", "이전 멱등 요청이 처리중입니다.");
		}
		Answer answer;
		try {
			answer = work.get();
		} catch (RuntimeException e) {
			idempotent.remove(key);
			throw e;
		}
		if (answer.status() >= 500) {
			// Nothing was executed, so nothing is remembered under the key.
			idempotent.remove(key);
			return answer;
		}
		mine.complete(answer);
		return answer;
	}

	private Answer confirm(Payment payment, JsonNode request) {
		String fault = payment.confirmFault;
		if ("DOWN".equals(fault)) {
			return error(500, "FAILED_INTERNAL_SYSTEM_PROCESSING", "내부 시스템 처리 작업이 실패했습니다.");
		}
		try {
			// Long enough for the other racers of a test to arrive while this one is still running.
			Thread.sleep(150);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		synchronized (payment) {
			if (!payment.orderId.equals(request.path("orderId").asString("")) || payment.total != request.path("amount").asLong(-1)) {
				return error(403, "FORBIDDEN_REQUEST", "허용되지 않은 요청입니다.");
			}
			if (!payment.status.equals("IN_PROGRESS")) {
				return error(400, "ALREADY_PROCESSED_PAYMENT", "이미 처리된 결제 입니다.");
			}
			if ("REJECT".equals(fault)) {
				payment.status = "ABORTED";
				return error(403, "REJECT_CARD_COMPANY", "결제 승인이 거절되었습니다.");
			}
			payment.status = "DONE";
			payment.approvedAt = now();
			payment.lastTransactionKey = txKey();
			payment.confirmExecutions.incrementAndGet();
			return new Answer(200, json.writeValueAsString(view(payment)));
		}
	}

	private Answer cancel(Payment payment, String reason, Long amount) {
		synchronized (payment) {
			if (!payment.status.equals("DONE") && !payment.status.equals("PARTIAL_CANCELED")) {
				return error(403, "FAKE_NOT_CANCELABLE", "this payment cannot be cancelled in its state");
			}
			long take = amount == null ? payment.balance : amount;
			if (take <= 0 || take > payment.balance) {
				return error(403, "FAKE_NOT_CANCELABLE_AMOUNT", "more than is left of this payment");
			}
			payment.balance -= take;
			// Seen on the real test API: a payment cancelled in parts stays PARTIAL_CANCELED when nothing is left;
			// only a cancel of the whole payment in one go makes it CANCELED. The balance is what tells.
			payment.status = payment.balance == 0 && payment.cancels.isEmpty() ? "CANCELED" : "PARTIAL_CANCELED";
			payment.lastTransactionKey = txKey();
			payment.cancelExecutions.incrementAndGet();
			Map<String, Object> cancel = new LinkedHashMap<>();
			cancel.put("transactionKey", payment.lastTransactionKey);
			cancel.put("cancelAmount", take);
			cancel.put("cancelReason", reason);
			cancel.put("canceledAt", now());
			cancel.put("cancelStatus", "DONE");
			cancel.put("refundableAmount", payment.balance);
			payment.cancels.add(cancel);
			return new Answer(200, json.writeValueAsString(view(payment)));
		}
	}

	private Answer found(Payment payment) {
		if (payment == null) {
			return error(404, "NOT_FOUND_PAYMENT", "존재하지 않는 결제 정보 입니다.");
		}
		synchronized (payment) {
			return new Answer(200, json.writeValueAsString(view(payment)));
		}
	}

	/** The Payment object, with the fields the documentation lists that matter here. */
	private Map<String, Object> view(Payment payment) {
		Map<String, Object> view = new LinkedHashMap<>();
		view.put("mId", "tvivarepublica");
		view.put("version", "2022-11-16");
		view.put("lastTransactionKey", payment.lastTransactionKey);
		view.put("paymentKey", payment.paymentKey);
		view.put("orderId", payment.orderId);
		view.put("orderName", "Invoice");
		view.put("currency", "KRW");
		view.put("method", "카드");
		view.put("type", "NORMAL");
		view.put("status", payment.status);
		view.put("requestedAt", now());
		view.put("approvedAt", payment.approvedAt);
		view.put("totalAmount", payment.reportedTotal);
		view.put("balanceAmount", payment.balance);
		view.put("cancels", payment.cancels.isEmpty() ? null : new ArrayList<>(payment.cancels));
		view.put("secret", null);
		return view;
	}

	private Answer error(int status, String code, String message) {
		return new Answer(status, json.writeValueAsString(Map.of("code", code, "message", message)));
	}

	private static String now() {
		return OffsetDateTime.now(ZoneOffset.ofHours(9)).truncatedTo(ChronoUnit.SECONDS).toString();
	}
}
