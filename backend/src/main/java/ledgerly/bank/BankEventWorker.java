package ledgerly.bank;

import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import ledgerly.billing.ReceiptService;
import ledgerly.billing.ReceiptService.Deposit;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Books the bank notifications waiting in the inbox.
 *
 * <p><b>Claiming.</b> A worker takes events with {@code FOR UPDATE SKIP LOCKED}, so several
 * workers never wait for each other and never take the same event, and marks them PROCESSING with
 * a lease. A worker that dies simply stops renewing nothing: when the lease runs out the event is
 * handed to the next worker.
 *
 * <p><b>Exactly once.</b> One transaction, under the scope of the tenant that owns the account
 * and as the system actor, first marks the event PROCESSED on the condition that this worker
 * still holds the lease, and then books the receipt. Both commit together or not at all. A worker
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
	private static final long MAX_AMOUNT = 10_000_000_000_000L;

	private record Claimed(long id, UUID tenantId, String payload, int attempts) {}

	/** The notification can never be booked as it is. */
	private static final class Unusable extends RuntimeException {
		Unusable(String message) {
			super(message);
		}
	}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ReceiptService receipts;
	private final BankSettings settings;
	private final JsonMapper json;
	private final String owner = "worker-" + UUID.randomUUID();
	private final ExecutorService wakeups = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "bank-event-wakeup");
		thread.setDaemon(true);
		return thread;
	});
	private final List<Consumer<String>> faults = new CopyOnWriteArrayList<>();

	BankEventWorker(JdbcTemplate jdbc, TransactionTemplate transactions, ReceiptService receipts, BankSettings settings,
			JsonMapper json) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.receipts = receipts;
		this.settings = settings;
		this.json = json;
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
		List<Claimed> claimed = jdbc.query("SELECT id, tenant_id, payload, attempts FROM bank_events_claim(?, ?, ?, ?)",
				(rs, i) -> new Claimed(rs.getLong("id"), rs.getObject("tenant_id", UUID.class), rs.getString("payload"),
						rs.getInt("attempts")),
				owner, settings.leaseSeconds(), settings.maxAttempts(), BATCH);
		claimed.forEach(this::process);
		return claimed.size();
	}

	private void process(Claimed event) {
		TenantContext.Scope previous = TenantContext.current();
		String previousRequestId = MDC.get("requestId");
		try {
			// Everything from here runs as the tenant that owns the account, and as nobody in particular.
			TenantContext.set(event.tenantId(), SystemActor.ID);
			MDC.put("requestId", "bank-event-" + event.id());
			transactions.executeWithoutResult(status -> {
				if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT bank_event_finish(?, ?)", Boolean.class, event.id(), owner))) {
					log.info("Bank event {} is no longer ours; leaving it", event.id());
					return;
				}
				Deposit deposit = parse(event);
				faults.forEach(fault -> fault.accept(event.payload()));
				receipts.book(deposit);
			});
		} catch (Unusable e) {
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

	/** Reads the mock bank's notification format into the source-independent {@link Deposit}. */
	private Deposit parse(Claimed event) {
		JsonNode node;
		try {
			node = json.readTree(event.payload());
		} catch (JacksonException e) {
			throw new Unusable("INVALID_PAYLOAD: not JSON");
		}
		JsonNode amount = node.path("amount");
		if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0 || amount.asLong() > MAX_AMOUNT) {
			throw new Unusable("INVALID_PAYLOAD: amount must be a positive whole number");
		}
		LocalDate valueDate;
		try {
			valueDate = LocalDate.parse(node.path("valueDate").asString(""));
		} catch (DateTimeParseException e) {
			throw new Unusable("INVALID_PAYLOAD: valueDate must be a date");
		}
		Map<String, Object> account = jdbc.queryForList("""
				SELECT b.id, t.currency FROM bank_accounts b JOIN tenants t ON t.id = b.tenant_id
				WHERE b.tenant_id = ? AND b.account_no = ?""", event.tenantId(), node.path("accountNo").asString("")).stream()
				.findFirst().orElseThrow(() -> new Unusable("UNKNOWN_ACCOUNT"));
		String currency = node.path("currency").asString("");
		if (!currency.equals(String.valueOf(account.get("currency")).strip())) {
			throw new Unusable("CURRENCY_MISMATCH: " + currency);
		}
		return new Deposit(BankWebhookController.SOURCE, node.path("eventId").asString(""), event.id(), (UUID) account.get("id"),
				amount.asLong(), valueDate, text(node, "payerName", 100), text(node, "memo", 200));
	}

	private static String text(JsonNode node, String field, int max) {
		String value = node.path(field).isString() ? node.path(field).asString().strip() : "";
		return value.isEmpty() ? null : value.length() > max ? value.substring(0, max) : value;
	}

	private static String describe(RuntimeException e) {
		String text = e instanceof ApiException api ? api.code() + ": " + api.getMessage()
				: e.getClass().getSimpleName() + ": " + e.getMessage();
		return text.length() > 300 ? text.substring(0, 300) : text;
	}
}
