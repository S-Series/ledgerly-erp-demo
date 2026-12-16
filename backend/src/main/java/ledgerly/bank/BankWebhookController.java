package ledgerly.bank;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Map;
import ledgerly.platform.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Where the bank reports deposits. The caller has no session; it proves itself with a signature.
 *
 * <p>This endpoint does one thing: it checks the signature and the timestamp, stores the
 * notification exactly as it arrived, and only then answers 2xx. It books nothing. If the server
 * dies right after answering, the notification is in the inbox and a worker will find it; if it
 * dies before, the bank got no 2xx and sends again, and the unique key on (source, event id)
 * makes the second arrival harmless. Booking in the request itself would tie the bank's retry
 * behaviour to our posting rules and locks.
 *
 * <p>The answer says what happened to the delivery, always with 200 once it is durable:
 * STORED, DUPLICATE (already have exactly this), CONFLICT (already have this id with other
 * content; set aside for a person) or QUARANTINED (the account is nobody's).
 */
@RestController
class BankWebhookController {
	/** The one notification source so far. A second source gets its own endpoint, parser and name. */
	static final String SOURCE = "MOCKBANK";
	private static final int MAX_BODY_BYTES = 16 * 1024;

	private final BankSettings settings;
	private final JdbcTemplate jdbc;
	private final JsonMapper json;
	private final BankEventWorker worker;

	BankWebhookController(BankSettings settings, JdbcTemplate jdbc, JsonMapper json, BankEventWorker worker) {
		this.settings = settings;
		this.jdbc = jdbc;
		this.json = json;
		this.worker = worker;
	}

	@PostMapping("/webhooks/bank")
	Map<String, String> receive(@RequestBody(required = false) byte[] body,
			@RequestHeader(value = BankSignature.TIMESTAMP_HEADER, required = false) String timestamp,
			@RequestHeader(value = BankSignature.SIGNATURE_HEADER, required = false) String signature) {
		String secret = settings.secret().orElseThrow(() -> new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
				"WEBHOOK_NOT_CONFIGURED", "No webhook secret is configured"));
		if (body == null || body.length == 0 || body.length > MAX_BODY_BYTES) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "The body is empty or too large");
		}
		if (!BankSignature.matches(secret, timestamp, body, signature)) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "The signature does not match");
		}
		long sentAt;
		try {
			sentAt = Long.parseLong(timestamp.strip());
		} catch (NumberFormatException e) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_TIMESTAMP", "The timestamp is not a number of seconds");
		}
		if (Math.abs(Instant.now().getEpochSecond() - sentAt) > settings.toleranceSeconds()) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_TIMESTAMP", "The timestamp is outside the accepted window");
		}

		// Only what is needed to file the event is read here; the worker validates the rest.
		String text;
		String eventId;
		String accountNo;
		try {
			text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
			JsonNode node = json.readTree(text);
			eventId = node.path("eventId").isString() ? node.path("eventId").asString().strip() : "";
			accountNo = node.path("accountNo").isString() ? node.path("accountNo").asString().strip() : "";
		} catch (CharacterCodingException | JacksonException e) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "The body is not a JSON document");
		}
		if (eventId.isEmpty() || eventId.length() > 100 || accountNo.isEmpty() || accountNo.length() > 30
				|| text.indexOf('\u0000') >= 0) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "eventId and accountNo are required");
		}

		String outcome = jdbc.queryForObject("SELECT bank_event_store(?, ?, ?, ?, ?)", String.class, SOURCE, eventId, text,
				BankSignature.sha256(body), accountNo);
		if ("STORED".equals(outcome)) {
			worker.wake();
		}
		return Map.of("status", outcome);
	}
}
