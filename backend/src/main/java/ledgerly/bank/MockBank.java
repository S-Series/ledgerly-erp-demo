package ledgerly.bank;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * A stand-in for the bank, present only when {@code ledgerly.mock-bank.enabled} is true. It is
 * built like the outside system it replaces: it knows nothing of the application's tables and
 * talks to it only by sending signed HTTP notifications to the webhook. It can also misbehave on
 * request, the way real notification channels do.
 */
@Component
@ConditionalOnProperty(name = "ledgerly.mock-bank.enabled", havingValue = "true")
public class MockBank {
	private static final Logger log = LoggerFactory.getLogger(MockBank.class);

	public enum Mode {
		/** One notification. */
		NORMAL,
		/** The same notification twice, byte for byte. */
		DUPLICATE,
		/** One notification, sent after a delay. */
		DELAYED,
		/** The notification, then the same event id again with a different amount. */
		WRONG_AMOUNT
	}

	public record Instruction(String accountNo, long amount, String memo, String payerName, LocalDate valueDate, Mode mode,
			int delaySeconds) {}

	public record Delivery(int httpStatus, String body) {}

	/** {@code scheduledInSeconds} is set, and {@code deliveries} empty, when the notification will be sent later. */
	public record Sent(String eventId, Mode mode, List<Delivery> deliveries, Integer scheduledInSeconds) {}

	private final BankSettings settings;
	private final Environment environment;
	private final JsonMapper json;
	private final String targetUrl;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
	private final ScheduledExecutorService later = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "mock-bank-delay");
		thread.setDaemon(true);
		return thread;
	});

	MockBank(BankSettings settings, Environment environment, JsonMapper json,
			@Value("${ledgerly.mock-bank.target-url:}") String targetUrl) {
		this.settings = settings;
		this.environment = environment;
		this.json = json;
		this.targetUrl = targetUrl == null ? "" : targetUrl.strip();
	}

	@PreDestroy
	void stop() {
		later.shutdownNow();
	}

	public Sent send(Instruction instruction) {
		String eventId = "MB-" + UUID.randomUUID();
		byte[] body = body(eventId, instruction, instruction.amount());
		List<Delivery> deliveries = new ArrayList<>();
		switch (instruction.mode()) {
			case NORMAL -> deliveries.add(deliver(body));
			case DUPLICATE -> {
				deliveries.add(deliver(body));
				deliveries.add(deliver(body));
			}
			case DELAYED -> {
				later.schedule(() -> {
					try {
						deliver(body);
					} catch (RuntimeException e) {
						log.warn("Delayed mock bank notification {} was not delivered", eventId, e);
					}
				}, instruction.delaySeconds(), TimeUnit.SECONDS);
				return new Sent(eventId, instruction.mode(), deliveries, instruction.delaySeconds());
			}
			case WRONG_AMOUNT -> {
				deliveries.add(deliver(body));
				deliveries.add(deliver(body(eventId, instruction, instruction.amount() + 1000)));
			}
		}
		return new Sent(eventId, instruction.mode(), deliveries, null);
	}

	private byte[] body(String eventId, Instruction instruction, long amount) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("eventId", eventId);
		fields.put("accountNo", instruction.accountNo());
		fields.put("amount", amount);
		fields.put("currency", "KRW");
		fields.put("valueDate", instruction.valueDate().toString());
		fields.put("payerName", instruction.payerName());
		fields.put("memo", instruction.memo());
		return json.writeValueAsString(fields).getBytes(StandardCharsets.UTF_8);
	}

	/** Signs at the moment of sending, as a bank would, and posts to the webhook. */
	private Delivery deliver(byte[] body) {
		String secret = settings.secret().orElseThrow();
		String timestamp = String.valueOf(Instant.now().getEpochSecond());
		String url = targetUrl.isEmpty()
				? "http://127.0.0.1:" + environment.getProperty("local.server.port", environment.getProperty("server.port", "8080"))
						+ "/webhooks/bank"
				: targetUrl;
		HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
				.header("Content-Type", "application/json")
				.header(BankSignature.TIMESTAMP_HEADER, timestamp)
				.header(BankSignature.SIGNATURE_HEADER, BankSignature.sign(secret, timestamp, body))
				.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
		try {
			HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
			return new Delivery(response.statusCode(), response.body());
		} catch (java.io.IOException e) {
			throw new IllegalStateException("The webhook could not be reached at " + url, e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
