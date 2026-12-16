package ledgerly.bank;

import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Settings of the bank notification path, read once at start-up. */
@Configuration
@EnableScheduling
public class BankSettings {
	/**
	 * The secret the mock bank signs with when no real one is configured. It is public by being in
	 * the source, which is fine for a stand-in that only exists in local runs and tests: it is used
	 * only while the mock bank is switched on, and a deployment that sets BANK_WEBHOOK_SECRET never
	 * falls back to it.
	 */
	static final String MOCK_SECRET = "mock-bank-secret-for-local-runs-only";

	private final String secret;
	private final boolean mockEnabled;
	private final long toleranceSeconds;
	private final boolean workerEnabled;
	private final int leaseSeconds;
	private final int maxAttempts;
	private final int backoffSeconds;

	BankSettings(@Value("${ledgerly.bank.webhook-secret:}") String secret,
			@Value("${ledgerly.mock-bank.enabled:false}") boolean mockEnabled,
			@Value("${ledgerly.bank.timestamp-tolerance-seconds:300}") long toleranceSeconds,
			@Value("${ledgerly.bank.worker.enabled:true}") boolean workerEnabled,
			@Value("${ledgerly.bank.worker.lease-seconds:60}") int leaseSeconds,
			@Value("${ledgerly.bank.worker.max-attempts:5}") int maxAttempts,
			@Value("${ledgerly.bank.worker.backoff-seconds:5}") int backoffSeconds) {
		this.secret = secret == null ? "" : secret.strip();
		this.mockEnabled = mockEnabled;
		this.toleranceSeconds = toleranceSeconds;
		this.workerEnabled = workerEnabled;
		this.leaseSeconds = leaseSeconds;
		this.maxAttempts = maxAttempts;
		this.backoffSeconds = backoffSeconds;
	}

	/** Empty when the webhook is not configured; it then accepts nothing. */
	public Optional<String> secret() {
		if (!secret.isEmpty()) {
			return Optional.of(secret);
		}
		return mockEnabled ? Optional.of(MOCK_SECRET) : Optional.empty();
	}

	public boolean mockEnabled() {
		return mockEnabled;
	}

	public long toleranceSeconds() {
		return toleranceSeconds;
	}

	public boolean workerEnabled() {
		return workerEnabled;
	}

	public int leaseSeconds() {
		return leaseSeconds;
	}

	public int maxAttempts() {
		return maxAttempts;
	}

	public int backoffSeconds() {
		return backoffSeconds;
	}
}
