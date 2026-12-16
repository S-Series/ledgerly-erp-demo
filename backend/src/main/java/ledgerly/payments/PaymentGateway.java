package ledgerly.payments;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * What the payment flow needs from a payment gateway, and nothing of how a particular gateway
 * speaks. Attempts, receipts and journal entries are written against this port; the Toss Payments
 * client is the one implementation.
 *
 * <p>Every call that changes something at the gateway takes an idempotency key, and the caller
 * derives that key from its own stored record, so repeating a call after a timeout or a crash can
 * never charge or refund twice.
 */
public interface PaymentGateway {
	/** The name receipts and attempts carry, e.g. TOSS. */
	String name();

	/** False when no keys are configured; nothing can then be started. */
	boolean configured();

	/** The key the browser SDK is initialised with. Public by design. */
	String clientKey();

	/**
	 * Asks the gateway to take the money for a payment the customer has authenticated.
	 *
	 * @throws Rejected when the gateway refused and the payment will not happen
	 * @throws Unavailable when the outcome is unknown (no answer, an error on its side, still in progress)
	 */
	Payment confirm(String paymentKey, String orderId, long amount, String idempotencyKey);

	/** The payment as the gateway knows it now; empty when it knows no such payment. */
	Optional<Payment> findByPaymentKey(String paymentKey);

	Optional<Payment> findByOrderId(String orderId);

	/** Returns money to the payer: all that is left when {@code amount} is null, else that much. */
	Payment cancel(String paymentKey, String reason, Long amount, String idempotencyKey);

	/** The gateway's settlement records for sales between the two dates, both included. */
	List<Settlement> settlements(LocalDate from, LocalDate to);

	/**
	 * A payment, reduced to what the books need. {@code status} is the gateway's own word; the
	 * ones that matter are IN_PROGRESS (authenticated, not confirmed), DONE, PARTIAL_CANCELED,
	 * CANCELED, ABORTED and EXPIRED.
	 */
	record Payment(String paymentKey, String orderId, String status, long totalAmount, long balanceAmount, String currency,
			String method, Instant approvedAt, List<Cancel> cancels) {
		public boolean approved() {
			return status.equals("DONE") || status.equals("PARTIAL_CANCELED") || status.equals("CANCELED");
		}
	}

	record Cancel(String transactionKey, long amount, String reason, Instant canceledAt, boolean done) {}

	/**
	 * One settlement record: a sale or, when {@code cancelTransactionKey} is set, a cancel.
	 * {@code fee} is the sum of all fees on the record.
	 */
	record Settlement(String paymentKey, String transactionKey, String orderId, String method, long amount, long fee,
			long payOutAmount, LocalDate soldDate, LocalDate paidOutDate, String cancelTransactionKey, Long cancelAmount) {}

	/** The gateway answered and said no. */
	final class Rejected extends RuntimeException {
		private final String code;

		public Rejected(String code, String message) {
			super(message);
			this.code = code;
		}

		public String code() {
			return code;
		}
	}

	/** Nobody knows yet what happened; ask again later. */
	final class Unavailable extends RuntimeException {
		public Unavailable(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
