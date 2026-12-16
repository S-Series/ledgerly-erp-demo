package ledgerly.payments;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import ledgerly.bank.BankEventWorker;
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
 * Where Toss Payments reports that a payment changed. Like the bank's webhook it only files the
 * notification in the inbox and answers; a worker does the rest.
 *
 * <p><b>Trust.</b> Nothing in the body is believed. It is used for one thing, the order id, and
 * the order id is used for two: to find the tenant through the attempt we stored ourselves, and to
 * ask Toss for the payment. If a webhook security key is configured the signature header is
 * checked as well, the way the Toss documentation describes it (HMAC-SHA256 over
 * {@code body:transmission-time}, any of the listed signatures may match, and the transmission
 * time must be recent); a notification that fails is refused and not stored. Without a key the
 * signature is not checked, and then a notification for an order nobody knows is dropped instead
 * of stored, so that an unsigned endpoint cannot be used to fill the inbox.
 *
 * <p><b>Duplicates.</b> Toss resends a notification until it gets a 200 and its payment
 * notifications carry no event id, so the key is derived: order id, status and the key of the
 * payment's last transaction. A resend has the same three and is the same event; a later change
 * (a cancel after the payment) has another transaction key and is a new one.
 */
@RestController
class TossWebhookController {
	static final String SIGNATURE_HEADER = "tosspayments-webhook-signature";
	static final String TIME_HEADER = "tosspayments-webhook-transmission-time";
	private static final int MAX_BODY_BYTES = 64 * 1024;

	private final TossSettings settings;
	private final JdbcTemplate jdbc;
	private final JsonMapper json;
	private final BankEventWorker worker;

	TossWebhookController(TossSettings settings, JdbcTemplate jdbc, JsonMapper json, BankEventWorker worker) {
		this.settings = settings;
		this.jdbc = jdbc;
		this.json = json;
		this.worker = worker;
	}

	@PostMapping("/webhooks/toss")
	Map<String, String> receive(@RequestBody(required = false) byte[] body,
			@RequestHeader(value = SIGNATURE_HEADER, required = false) String signature,
			@RequestHeader(value = TIME_HEADER, required = false) String sentAt) {
		if (!settings.configured()) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_GATEWAY_NOT_CONFIGURED", "No payment gateway keys are configured");
		}
		if (body == null || body.length == 0 || body.length > MAX_BODY_BYTES) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "The body is empty or too large");
		}
		boolean signed = settings.webhookSecurityKey().isPresent();
		if (signed) {
			verify(settings.webhookSecurityKey().get(), body, signature, sentAt);
		}

		String text;
		JsonNode node;
		try {
			text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
			node = json.readTree(text);
		} catch (CharacterCodingException | JacksonException e) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "The body is not a JSON document");
		}
		if (!node.path("eventType").asString("").equals("PAYMENT_STATUS_CHANGED")) {
			// Virtual-account deposits, payouts and the rest are not part of this integration.
			return Map.of("status", "IGNORED");
		}
		JsonNode data = node.path("data");
		String orderId = data.path("orderId").asString("");
		if (!orderId.matches("[A-Za-z0-9_=-]{6,64}") || text.indexOf('\u0000') >= 0) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "data.orderId is required");
		}
		String key = sha256(orderId + "|" + data.path("status").asString("") + "|"
				+ data.path("lastTransactionKey").asString(node.path("createdAt").asString("")));
		if (!signed && jdbc.queryForList("SELECT 1 FROM payment_attempt_owner(?)", orderId).isEmpty()) {
			return Map.of("status", "IGNORED");
		}
		// The body is a hint, so two deliveries with the same key are one event whatever else they say.
		String outcome = jdbc.queryForObject("SELECT payment_event_store(?, ?, ?, ?, ?)", String.class, TossInbox.SOURCE,
				"PSC-" + key.substring(0, 48), text, key, orderId);
		if ("STORED".equals(outcome)) {
			worker.wake();
		}
		return Map.of("status", outcome);
	}

	private void verify(String securityKey, byte[] body, String signature, String sentAt) {
		if (signature == null || sentAt == null || !signature.strip().startsWith("v1:")) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "The signature is missing");
		}
		byte[] expected = hmac(securityKey, body, sentAt.strip());
		boolean matches = false;
		// The header lists one or more signatures, each with its own version prefix: "v1:AAA,v1:BBB".
		for (String listed : signature.strip().split(",")) {
			String candidate = listed.strip();
			if (!candidate.startsWith("v1:")) {
				continue;
			}
			try {
				// Every candidate is compared, in constant time each; no early exit on a match.
				matches |= MessageDigest.isEqual(expected, Base64.getDecoder().decode(candidate.substring(3).strip()));
			} catch (IllegalArgumentException e) {
				// Not base64: cannot match.
			}
		}
		if (!matches) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "The signature does not match");
		}
		try {
			Instant sent = OffsetDateTime.parse(sentAt.strip()).toInstant();
			if (Duration.between(sent, Instant.now()).abs().getSeconds() > settings.webhookToleranceSeconds()) {
				throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_TIMESTAMP", "The transmission time is outside the accepted window");
			}
		} catch (DateTimeParseException e) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_TIMESTAMP", "The transmission time is not a timestamp");
		}
	}

	/** HMAC-SHA256 over the raw body, a colon and the transmission time, as the notification was sent. */
	static byte[] hmac(String securityKey, byte[] body, String sentAt) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(securityKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			mac.update(body);
			return mac.doFinal((":" + sentAt).getBytes(StandardCharsets.UTF_8));
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	private static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}
}