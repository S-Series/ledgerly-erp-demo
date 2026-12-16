package ledgerly.bank;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import ledgerly.bank.InboxHandler.UnusableEvent;
import ledgerly.platform.ApiException;
import ledgerly.platform.SystemActor;
import ledgerly.platform.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Books the notifications waiting in the inbox. What a notification means is up to the
 * {@link InboxHandler} of its source; everything else here is the same for every source.
 *
 * <p><b>Claiming.</b> A worker takes events with {@code FOR UPDATE SKIP LOCKED}, so several
 * workers never wait for each other and never take the same event, and marks them PROCESSING with
 * a lease. A worker that dies simply stops renewing nothing: when the lease runs out the event is
 * handed to the next worker.
 *
 * <p><b>Exactly once.</b> One transaction, under the scope of the tenant the event belongs to
 * and as the system actor, first marks the event PROCESSED on the condition that this worker
 * still holds the lease, and then lets the handler book. Both commit together or not at all. A worker
 * whose lease was taken over fails that condition and books nothing. Behind that stands a unique
 * key on the receipt's event id.
 *
 * <p><b>Failure.</b> An attempt that fails releases the event for a later attempt, after a delay
 * that doubles each time, and after the last allowed attempt marks it FAILED. Content that no
 * retry can fix (no amount, wrong currency) is QUARANTINED at once. Both wait for a person and
 * show up in the reconciliation.
 */
@Component
public class BankEventWorker {
	private static final Logger log = LoggerFactory.getLogger(BankEventWorker.class);
	private static final int BATCH = 20;

	private record Claimed(long id, UUID tenantId, String source, String payload, int attempts) {}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final Map<String, InboxHandler> handlers;
	private final BankSettings settings;
	private final String owner = "worker-" + UUID.randomUUID();
	private final ExecutorService wakeups = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "bank-event-wakeup");
		thread.setDaemon(true);
		return thread;
	});
	private final List<Consumer<String>> faults = new CopyOnWriteArrayList<>();

	BankEventWorker(JdbcTemplate jdbc, TransactionTemplate transactions, List<InboxHandler> handlers, BankSettings settings) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.handlers = handlers.stream().collect(Collectors.toMap(InboxHandler::source, Function.identity()));
		this.settings = settings;
	}

	/**
	 * A seam for tests: each fault is handed the payload of an event just before it is booked and
	 * may throw, which fails that attempt the way a crash or a database error would. Returns the
	 * handle that removes the fault again.
	 */
	public Runnable injectFault(Consumer<String> fault) {
		faults.add(fault);
		return () -> faults.remove(fault);
	}

	@Scheduled(fixedDelayString = "${ledgerly.bank.worker.poll-ms:2000}", initialDelayString = "${ledgerly.bank.worker.poll-ms:2000}")
	void poll() {
		if (settings.workerEnabled()) {
			drain();
		}
	}

	/** Asks for a run right away instead of at the next poll; called after a notification was stored. */
	public void wake() {
		if (settings.workerEnabled()) {
			try {
				wakeups.execute(this::drain);
			} catch (RejectedExecutionException e) {
				// Shutting down; the event stays in the inbox for the next start.
			}
		}
	}

	@PreDestroy
	void stop() {
		wakeups.shutdownNow();
	}

	private synchronized void drain() {
		try {
			for (int round = 0; round < 50 && runOnce() > 0; round++) {
				// Keep going while there is work.
			}
		} catch (RuntimeException e) {
			log.warn("Bank event run failed; the events stay in the inbox", e);
		}
	}

	/** Claims one batch and processes it. Returns how many events were claimed. */
	public int runOnce() {
		List<Claimed> claimed = jdbc.query("SELECT id, tenant_id, source, payload, attempts FROM bank_events_claim(?, ?, ?, ?)",
				(rs, i) -> new Claimed(rs.getLong("id"), rs.getObject("tenant_id", UUID.class), rs.getString("source"), rs.getString("payload"),
						rs.getInt("attempts")),
				owner, settings.leaseSeconds(), settings.maxAttempts(), BATCH);
		claimed.forEach(this::process);
		return claimed.size();
	}

	private void process(Claimed event) {
		TenantContext.Scope previous = TenantContext.current();
		String previousRequestId = MDC.get("requestId");
		try {
			// Everything from here runs as the tenant the event belongs to, and as nobody in particular.
			TenantContext.set(event.tenantId(), SystemActor.ID);
			MDC.put("requestId", "bank-event-" + event.id());
			InboxHandler handler = handlers.get(event.source());
			if (handler == null) {
				throw new UnusableEvent("UNKNOWN_SOURCE: " + event.source());
			}
			Runnable booking = handler.prepare(event.id(), event.tenantId(), event.payload());
			transactions.executeWithoutResult(status -> {
				if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT bank_event_finish(?, ?)", Boolean.class, event.id(), owner))) {
					log.info("Bank event {} is no longer ours; leaving it", event.id());
					return;
				}
				faults.forEach(fault -> fault.accept(event.payload()));
				booking.run();
			});
		} catch (UnusableEvent e) {
			release(event, "QUARANTINED", e.getMessage(), 0);
		} catch (RuntimeException e) {
			boolean last = event.attempts() >= settings.maxAttempts();
			long delay = Math.min(3600, (long) settings.backoffSeconds() << Math.min(event.attempts() - 1, 10));
			log.warn("Bank event {} failed on attempt {}: {}", event.id(), event.attempts(), describe(e));
			release(event, last ? "FAILED" : "RECEIVED", describe(e), last ? 0 : (int) delay);
		} finally {
			if (previous == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(previous.tenantId(), previous.userId());
			}
			if (previousRequestId == null) {
				MDC.remove("requestId");
			} else {
				MDC.put("requestId", previousRequestId);
			}
		}
	}

	private void release(Claimed event, String status, String error, int delaySeconds) {
		try {
			jdbc.queryForObject("SELECT bank_event_release(?, ?, ?, ?, ?)", Boolean.class, event.id(), owner, status, error,
					delaySeconds);
		} catch (RuntimeException e) {
			// The lease will run out and the event will be claimed again.
			log.warn("Could not release bank event {}", event.id(), e);
		}
	}

	private static String describe(RuntimeException e) {
		String text = e instanceof ApiException api ? api.code() + ": " + api.getMessage()
				: e.getClass().getSimpleName() + ": " + e.getMessage();
		return text.length() > 300 ? text.substring(0, 300) : text;
	}
}
