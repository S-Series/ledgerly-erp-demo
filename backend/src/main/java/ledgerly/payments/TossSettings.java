package ledgerly.payments;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Settings of the Toss Payments connection, read once at start-up. All keys come from the
 * environment; there is no default key in the code.
 *
 * <p>This demo only ever talks to Toss in test mode. A key that does not carry the test prefix is
 * refused here, so pointing the demo at a live merchant account by accident cannot move real money.
 */
@Component
class TossSettings {
	private static final Logger log = LoggerFactory.getLogger(TossSettings.class);

	private final String secretKey;
	private final String clientKey;
	private final String baseUrl;
	private final String webhookSecurityKey;
	private final long webhookToleranceSeconds;
	private final boolean recoveryEnabled;
	private final int recoveryConfirmAgeSeconds;
	private final int readyExpirySeconds;

	TossSettings(@Value("${ledgerly.toss.secret-key:}") String secretKey,
			@Value("${ledgerly.toss.client-key:}") String clientKey,
			@Value("${ledgerly.toss.api-base-url:https://api.tosspayments.com}") String baseUrl,
			@Value("${ledgerly.toss.webhook-security-key:}") String webhookSecurityKey,
			@Value("${ledgerly.toss.webhook-tolerance-seconds:300}") long webhookToleranceSeconds,
			@Value("${ledgerly.toss.recovery.enabled:true}") boolean recoveryEnabled,
			@Value("${ledgerly.toss.recovery.confirm-age-seconds:60}") int recoveryConfirmAgeSeconds,
			@Value("${ledgerly.toss.recovery.ready-expiry-seconds:3600}") int readyExpirySeconds) {
		String secret = strip(secretKey);
		String client = strip(clientKey);
		if ((!secret.isEmpty() && !secret.startsWith("test_")) || (!client.isEmpty() && !client.startsWith("test_"))) {
			log.error("The Toss keys are not test keys. This demo runs in test mode only; the gateway stays switched off.");
			secret = "";
			client = "";
		}
		this.secretKey = secret;
		this.clientKey = client;
		this.baseUrl = strip(baseUrl).replaceAll("/+$", "");
		this.webhookSecurityKey = strip(webhookSecurityKey);
		this.webhookToleranceSeconds = webhookToleranceSeconds;
		this.recoveryEnabled = recoveryEnabled;
		this.recoveryConfirmAgeSeconds = recoveryConfirmAgeSeconds;
		this.readyExpirySeconds = readyExpirySeconds;
	}

	private static String strip(String value) {
		return value == null ? "" : value.strip();
	}

	boolean configured() {
		return !secretKey.isEmpty() && !clientKey.isEmpty();
	}

	String secretKey() {
		return secretKey;
	}

	String clientKey() {
		return clientKey;
	}

	String baseUrl() {
		return baseUrl;
	}

	/** Empty when webhook signatures are not checked; see {@link TossWebhookController}. */
	Optional<String> webhookSecurityKey() {
		return webhookSecurityKey.isEmpty() ? Optional.empty() : Optional.of(webhookSecurityKey);
	}

	long webhookToleranceSeconds() {
		return webhookToleranceSeconds;
	}

	boolean recoveryEnabled() {
		return recoveryEnabled;
	}

	int recoveryConfirmAgeSeconds() {
		return recoveryConfirmAgeSeconds;
	}

	int readyExpirySeconds() {
		return readyExpirySeconds;
	}
}
