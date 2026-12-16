package ledgerly.payments;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Toss Payments core API (v1), as documented at docs.tosspayments.com: Basic authentication
 * with the secret key as the user name and no password, JSON bodies, an {@code Idempotency-Key}
 * header on POST requests, and errors as {@code {"code": ..., "message": ...}}.
 *
 * <p>How an answer is read decides what the caller may do next, so it is spelled out once here:
 * <ul>
 * <li>2xx: the payment as it is now.
 * <li>404 on a lookup: the gateway knows no such payment.
 * <li>401, 409, 429 and 5xx, and no answer at all: {@link Unavailable}. The payment may or may not
 * have gone through (409 is "the earlier request with this idempotency key is still running"), or
 * the fault is ours (a wrong key). Nothing is concluded; the caller asks again later.
 * <li>Any other 4xx: {@link Rejected}. The gateway said no and repeating the call will not help.
 * </ul>
 */
@Component
class TossGateway implements PaymentGateway {
	private static final Duration TIMEOUT = Duration.ofSeconds(30);
	/** The documentation asks for at least 60 seconds on the settlement lookup. */
	private static final Duration SETTLEMENT_TIMEOUT = Duration.ofSeconds(70);
	private static final int SETTLEMENT_PAGE = 1000;

	private record Answer(int status, JsonNode body) {
		String code() {
			return body.path("code").asString("");
		}
	}

	private final TossSettings settings;
	private final JsonMapper json;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	TossGateway(TossSettings settings, JsonMapper json) {
		this.settings = settings;
		this.json = json;
	}

	@Override
	public String name() {
		return "TOSS";
	}

	@Override
	public boolean configured() {
		return settings.configured();
	}

	@Override
	public String clientKey() {
		return settings.clientKey();
	}

	@Override
	public Payment confirm(String paymentKey, String orderId, long amount, String idempotencyKey) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("paymentKey", paymentKey);
		body.put("orderId", orderId);
		body.put("amount", amount);
		Answer answer = send("POST", "/v1/payments/confirm", body, idempotencyKey, TIMEOUT);
		if (answer.status() / 100 == 2) {
			return payment(answer.body());
		}
		if (answer.code().equals("ALREADY_PROCESSED_PAYMENT")) {
			// Somebody (an earlier call of ours) already confirmed it; what counts is its state now.
			return findByPaymentKey(paymentKey)
					.orElseThrow(() -> new Unavailable("The payment is reported as processed but cannot be found", null));
		}
		throw failure(answer);
	}

	@Override
	public Optional<Payment> findByPaymentKey(String paymentKey) {
		return find("/v1/payments/" + encode(paymentKey));
	}

	@Override
	public Optional<Payment> findByOrderId(String orderId) {
		return find("/v1/payments/orders/" + encode(orderId));
	}

	private Optional<Payment> find(String path) {
		Answer answer = send("GET", path, null, null, TIMEOUT);
		if (answer.status() / 100 == 2) {
			return Optional.of(payment(answer.body()));
		}
		if (answer.status() == 404) {
			return Optional.empty();
		}
		throw new Unavailable("Lookup failed: " + answer.status() + " " + answer.code(), null);
	}

	@Override
	public Payment cancel(String paymentKey, String reason, Long amount, String idempotencyKey) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("cancelReason", reason);
		if (amount != null) {
			body.put("cancelAmount", amount);
		}
		Answer answer = send("POST", "/v1/payments/" + encode(paymentKey) + "/cancel", body, idempotencyKey, TIMEOUT);
		if (answer.status() / 100 == 2) {
			return payment(answer.body());
		}
		throw failure(answer);
	}

	@Override
	public List<Settlement> settlements(LocalDate from, LocalDate to) {
		List<Settlement> all = new ArrayList<>();
		for (int page = 1; page <= 50; page++) {
			Answer answer = send("GET", "/v1/settlements?startDate=" + from + "&endDate=" + to + "&dateType=soldDate&page=" + page
					+ "&size=" + SETTLEMENT_PAGE, null, null, SETTLEMENT_TIMEOUT);
			if (answer.status() / 100 != 2 || !answer.body().isArray()) {
				throw new Unavailable("Settlement lookup failed: " + answer.status() + " " + answer.code(), null);
			}
			for (JsonNode row : answer.body()) {
				all.add(settlement(row));
			}
			if (answer.body().size() < SETTLEMENT_PAGE) {
				break;
			}
		}
		return all;
	}

	// --- Wire format ----------------------------------------------------------------------------

	private Answer send(String method, String path, Map<String, Object> body, String idempotencyKey, Duration timeout) {
		if (!settings.configured()) {
			throw new Unavailable("The payment gateway is not configured", null);
		}
		try {
			HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(settings.baseUrl() + path)).timeout(timeout)
					// The secret key is the user name and the password is empty: base64("{secretKey}:").
					.header("Authorization", "Basic " + Base64.getEncoder()
							.encodeToString((settings.secretKey() + ":").getBytes(StandardCharsets.UTF_8)));
			if (body == null) {
				request.method(method, HttpRequest.BodyPublishers.noBody());
			} else {
				request.header("Content-Type", "application/json")
						.method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8));
			}
			if (idempotencyKey != null) {
				request.header("Idempotency-Key", idempotencyKey);
			}
			HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			JsonNode node;
			try {
				node = response.body() == null || response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
			} catch (JacksonException e) {
				if (response.statusCode() / 100 == 2) {
					throw new Unavailable("The gateway's answer could not be read", e);
				}
				node = json.createObjectNode();
			}
			return new Answer(response.statusCode(), node);
		} catch (IOException e) {
			throw new Unavailable("The gateway did not answer: " + e.getClass().getSimpleName(), e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new Unavailable("Interrupted while waiting for the gateway", e);
		}
	}

	private static RuntimeException failure(Answer answer) {
		int status = answer.status();
		String code = answer.code().isEmpty() ? "HTTP_" + status : answer.code();
		if (status == 401 || status == 409 || status == 429 || status >= 500 || status < 400) {
			return new Unavailable("The gateway answered " + status + " " + code, null);
		}
		String message = answer.body().path("message").asString("");
		return new Rejected(code, message.length() > 300 ? message.substring(0, 300) : message);
	}

	private static Payment payment(JsonNode node) {
		List<Cancel> cancels = new ArrayList<>();
		for (JsonNode cancel : node.path("cancels")) {
			cancels.add(new Cancel(cancel.path("transactionKey").asString(""), cancel.path("cancelAmount").asLong(0),
					cancel.path("cancelReason").asString(""), instant(cancel.path("canceledAt")),
					// "DONE" means the cancel went through; a payment method that cancels asynchronously reports other states first.
					cancel.path("cancelStatus").asString("DONE").equals("DONE")));
		}
		return new Payment(node.path("paymentKey").asString(""), node.path("orderId").asString(""), node.path("status").asString(""),
				node.path("totalAmount").asLong(0), node.path("balanceAmount").asLong(0), node.path("currency").asString(""),
				node.path("method").asString(""), instant(node.path("approvedAt")), List.copyOf(cancels));
	}

	private static Settlement settlement(JsonNode node) {
		long fee = 0;
		for (JsonNode part : node.path("fees")) {
			fee += part.path("fee").asLong(0);
		}
		JsonNode cancel = node.path("cancel");
		boolean canceled = cancel.isObject();
		return new Settlement(node.path("paymentKey").asString(""), node.path("transactionKey").asString(""),
				node.path("orderId").asString(""), node.path("method").asString(""), node.path("amount").asLong(0), fee,
				node.path("payOutAmount").asLong(0), date(node.path("soldDate")), date(node.path("paidOutDate")),
				canceled ? cancel.path("transactionKey").asString(node.path("transactionKey").asString("")) : null,
				canceled ? cancel.path("cancelAmount").asLong(0) : null);
	}

	private static Instant instant(JsonNode node) {
		try {
			return node.isString() ? OffsetDateTime.parse(node.asString()).toInstant() : null;
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	private static LocalDate date(JsonNode node) {
		try {
			return node.isString() ? LocalDate.parse(node.asString()) : null;
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
	}
}
