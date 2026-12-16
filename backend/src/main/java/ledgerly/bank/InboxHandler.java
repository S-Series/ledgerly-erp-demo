package ledgerly.bank;

import java.util.UUID;

/**
 * What one notification source contributes to the inbox worker: how to turn its stored
 * notification into bookings. Storing, claiming, leases, retries and the exactly-once mark are
 * the worker's and the same for every source.
 */
public interface InboxHandler {
	/** The source name its notifications are stored under. */
	String source();

	/**
	 * Called outside any transaction, under the tenant's scope. Do here what must not hold a
	 * database transaction open, such as asking the source over the network what really happened.
	 * The returned work then runs inside the transaction that marks the event processed, so it and
	 * the mark commit together or not at all.
	 *
	 * @throws UnusableEvent when no retry can make this notification bookable
	 */
	Runnable prepare(long eventId, UUID tenantId, String payload);

	/** The notification can never be booked as it is; it is set aside for a person. */
	final class UnusableEvent extends RuntimeException {
		public UnusableEvent(String message) {
			super(message);
		}
	}
}