package ledgerly.payments;

import java.util.Optional;
import java.util.UUID;
import ledgerly.bank.InboxHandler;
import ledgerly.payments.PaymentGateway.Payment;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Handles a stored Toss notification. The notification says "something changed about this order";
 * what changed is not taken from it. The payment is fetched from Toss with our own secret key, and
 * the books are brought to that state. A forged, stale, duplicated or reordered notification can
 * therefore do no more than cause one lookup.
 */
@Component
class TossInbox implements InboxHandler {
	static final String SOURCE = "TOSS";

	private final PaymentGateway gateway;
	private final PaymentService payments;
	private final JsonMapper json;

	TossInbox(PaymentGateway gateway, PaymentService payments, JsonMapper json) {
		this.gateway = gateway;
		this.payments = payments;
		this.json = json;
	}

	@Override
	public String source() {
		return SOURCE;
	}

	@Override
	public Runnable prepare(long eventId, UUID tenantId, String payload) {
		String orderId;
		try {
			orderId = json.readTree(payload).path("data").path("orderId").asString("");
		} catch (JacksonException e) {
			throw new UnusableEvent("INVALID_PAYLOAD: not JSON");
		}
		// Outside the booking transaction: a slow gateway must not hold a database transaction open.
		// If the gateway does not answer this throws, and the worker tries the event again later.
		Optional<Payment> payment = gateway.findByOrderId(orderId);
		if (payment.isEmpty()) {
			throw new UnusableEvent("NOT_FOUND_AT_GATEWAY: the gateway knows no payment for order " + orderId);
		}
		return () -> {
			if (!payments.applyByOrderId(orderId, payment.get())) {
				throw new UnusableEvent("UNKNOWN_ORDER: " + orderId);
			}
		};
	}
}