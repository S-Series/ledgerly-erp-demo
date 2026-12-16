package ledgerly.payments;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Looks for payment attempts whose outcome was never recorded and has {@link PaymentService}
 * settle each one against the gateway. This is what makes a crash between the gateway's "yes" and
 * our commit harmless: the attempt was marked CONFIRMING before the gateway was asked, so it is
 * found here and the gateway is asked what became of it.
 */
@Component
public class PaymentRecovery {
	private static final Logger log = LoggerFactory.getLogger(PaymentRecovery.class);
	private static final int BATCH = 50;

	private final JdbcTemplate jdbc;
	private final PaymentService payments;
	private final PaymentGateway gateway;
	private final TossSettings settings;

	PaymentRecovery(JdbcTemplate jdbc, PaymentService payments, PaymentGateway gateway, TossSettings settings) {
		this.jdbc = jdbc;
		this.payments = payments;
		this.gateway = gateway;
		this.settings = settings;
	}

	@Scheduled(fixedDelayString = "${ledgerly.toss.recovery.poll-ms:30000}", initialDelayString = "${ledgerly.toss.recovery.poll-ms:30000}")
	void poll() {
		if (settings.recoveryEnabled() && gateway.configured()) {
			runOnce(settings.recoveryConfirmAgeSeconds());
		}
	}

	/**
	 * One sweep over the attempts that have been CONFIRMING for at least {@code confirmAgeSeconds}
	 * and the attempts nobody came back to. Returns how many were looked at. A failure on one
	 * attempt (the gateway is down, the period is closed) leaves it for the next sweep.
	 */
	public int runOnce(int confirmAgeSeconds) {
		record Pending(UUID tenantId, UUID id) {}
		var pending = jdbc.query("SELECT tenant_id, id FROM payment_attempts_pending(?, ?, ?)",
				(rs, i) -> new Pending(rs.getObject("tenant_id", UUID.class), rs.getObject("id", UUID.class)),
				confirmAgeSeconds, settings.readyExpirySeconds(), BATCH);
		for (Pending attempt : pending) {
			try {
				payments.recover(attempt.tenantId(), attempt.id());
			} catch (RuntimeException e) {
				log.warn("Payment attempt {} could not be settled yet: {}", attempt.id(), e.toString());
			}
		}
		return pending.size();
	}
}