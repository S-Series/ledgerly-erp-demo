package ledgerly.demo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import ledgerly.bank.BankEventWorker;
import ledgerly.bank.MockBank;
import ledgerly.ledger.Ledger;
import ledgerly.platform.ApiException;
import ledgerly.platform.TenantContext;
import ledgerly.sales.SalesOrderService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A few scripted situations that show, on a demo tenant, how the integrity rules behave: a bank
 * deposit that settles an open invoice, the same bank notification delivered twice, and several
 * approvals of one order at the same instant.
 *
 * <p>They invent nothing: every step goes through the same services, webhook and worker as real
 * use, so what the panel shows is the application's real answer. The one liberty is in the
 * approval scenario, where the order is written and submitted in the name of the tenant's sales
 * member (an approver may not approve an order of their own), and the audit trail says so in the
 * order's note. Every scenario refuses a tenant that is not marked as a demo tenant, and all of them
 * are off unless the server is started with {@code DEMO_SCENARIOS_ENABLED=true}.
 */
@Service
public class DemoScenarios {
	public record Status(boolean enabled, boolean demoTenant, boolean mockBank) {}

	/** {@code log} is what happened, in order; {@code facts} are the figures a screen may want to show or link to. */
	public record Outcome(String scenario, List<String> log, Map<String, Object> facts) {}

	private record OpenInvoice(UUID id, String invoiceNo, long open, String customer) {}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ObjectProvider<MockBank> mockBank;
	private final SalesOrderService orders;
	private final BankEventWorker worker;
	private final boolean enabled;

	DemoScenarios(JdbcTemplate jdbc, TransactionTemplate transactions, ObjectProvider<MockBank> mockBank, SalesOrderService orders,
			BankEventWorker worker, @Value("${ledgerly.demo.scenarios-enabled:false}") boolean enabled) {
		this.worker = worker;
		this.enabled = enabled;
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.mockBank = mockBank;
		this.orders = orders;
	}

	public Status status() {
		return new Status(enabled, isDemoTenant(), mockBank.getIfAvailable() != null);
	}

	private boolean isDemoTenant() {
		UUID tenantId = TenantContext.required().tenantId();
		return Boolean.TRUE.equals(transactions.execute(tx -> jdbc.queryForObject("SELECT demo FROM tenants WHERE id = ?", Boolean.class, tenantId)));
	}

	private void requireDemoTenant() {
		if (!enabled) {
			throw new ApiException(HttpStatus.FORBIDDEN, "DEMO_SCENARIOS_DISABLED", "Demo scenarios are switched off on this server");
		}
		if (!isDemoTenant()) {
			throw new ApiException(HttpStatus.FORBIDDEN, "NOT_A_DEMO_TENANT", "Demo scenarios run only on demo tenants");
		}
	}

	// --- Bank deposits ------------------------------------------------------------------------

	/** The mock bank reports a deposit that names the oldest open invoice; the worker books and applies it. */
	public Outcome bankDeposit() {
		return deposit("bank-deposit", MockBank.Mode.NORMAL);
	}

	/** The same notification arrives twice, byte for byte; it is stored once and booked once. */
	public Outcome duplicateWebhook() {
		return deposit("duplicate-webhook", MockBank.Mode.DUPLICATE);
	}

	private Outcome deposit(String scenario, MockBank.Mode mode) {
		requireDemoTenant();
		MockBank bank = mockBank.getIfAvailable();
		if (bank == null) {
			throw new ApiException(HttpStatus.CONFLICT, "MOCK_BANK_DISABLED", "The mock bank is not enabled on this server");
		}
		UUID tenantId = TenantContext.required().tenantId();
		OpenInvoice invoice = transactions.execute(tx -> jdbc.query("""
				SELECT i.id, i.invoice_no, i.total - i.paid_amount - i.credited_amount AS open, c.name
				FROM invoices i JOIN customers c ON c.tenant_id = i.tenant_id AND c.id = i.customer_id
				WHERE i.tenant_id = ? AND i.status IN ('OPEN', 'PARTIALLY_PAID') ORDER BY i.due_date, i.invoice_no LIMIT 1""",
				(rs, i) -> new OpenInvoice(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getString(4)), tenantId)
				.stream().findFirst().orElse(null));
		if (invoice == null) {
			throw new ApiException(HttpStatus.CONFLICT, "NO_OPEN_INVOICE", "There is no open invoice to pay");
		}
		String accountNo = transactions.execute(tx -> jdbc.queryForList(
				"SELECT account_no FROM bank_accounts WHERE tenant_id = ? ORDER BY account_no LIMIT 1", String.class, tenantId))
				.stream().findFirst().orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "NO_BANK_ACCOUNT", "The tenant has no bank account"));

		List<String> log = new ArrayList<>();
		log.add("Oldest open invoice: " + invoice.invoiceNo() + " of " + invoice.customer() + ", still owed " + invoice.open());
		MockBank.Sent sent = bank.send(new MockBank.Instruction(accountNo, invoice.open(), invoice.invoiceNo(), invoice.customer(),
				Ledger.today(), mode, 0));
		for (int i = 0; i < sent.deliveries().size(); i++) {
			MockBank.Delivery delivery = sent.deliveries().get(i);
			log.add("Notification " + sent.eventId() + " delivery " + (i + 1) + ": HTTP " + delivery.httpStatus() + " " + delivery.body());
		}

		// The webhook only stores the notification; the worker books it. Its next round is asked for now
		// instead of waiting for the timer, which changes when it runs and nothing about what it does.
		String status = null;
		for (int attempt = 0; attempt < 60; attempt++) {
			worker.runOnce();
			status = transactions.execute(tx -> jdbc.queryForList(
					"SELECT status FROM bank_events WHERE tenant_id = ? AND source = 'MOCKBANK' AND event_id = ?", String.class, tenantId,
					sent.eventId())).stream().findFirst().orElse(null);
			if ("PROCESSED".equals(status) || "FAILED".equals(status) || "QUARANTINED".equals(status)) {
				break;
			}
			try {
				Thread.sleep(250);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		Map<String, Object> facts = new LinkedHashMap<>();
		facts.put("invoiceId", invoice.id());
		facts.put("invoiceNo", invoice.invoiceNo());
		facts.put("amount", invoice.open());
		facts.put("eventId", sent.eventId());
		facts.put("eventStatus", status);
		facts.put("deliveries", sent.deliveries().size());
		transactions.executeWithoutResult(tx -> {
			facts.put("storedEvents", jdbc.queryForObject(
					"SELECT count(*) FROM bank_events WHERE tenant_id = ? AND source = 'MOCKBANK' AND event_id = ?", Long.class, tenantId,
					sent.eventId()));
			List<Map<String, Object>> receipts = jdbc.queryForList("""
					SELECT r.id, r.receipt_no, r.amount, r.status FROM receipts r JOIN bank_events e ON e.tenant_id = r.tenant_id AND e.id = r.bank_event_id
					WHERE r.tenant_id = ? AND e.source = 'MOCKBANK' AND e.event_id = ?""", tenantId, sent.eventId());
			facts.put("receipts", receipts.size());
			if (!receipts.isEmpty()) {
				facts.put("receiptNo", receipts.get(0).get("receipt_no"));
			}
			Map<String, Object> after = jdbc.queryForMap(
					"SELECT status, total - paid_amount - credited_amount AS open FROM invoices WHERE tenant_id = ? AND id = ?", tenantId, invoice.id());
			facts.put("invoiceStatus", after.get("status"));
			facts.put("invoiceOpen", after.get("open"));
		});
		log.add("Bank event " + status + "; stored " + facts.get("storedEvents") + " time(s), booked as " + facts.get("receipts") + " receipt(s)"
				+ (facts.containsKey("receiptNo") ? " (" + facts.get("receiptNo") + ")" : ""));
		log.add("Invoice " + invoice.invoiceNo() + " is now " + facts.get("invoiceStatus") + ", still owed " + facts.get("invoiceOpen"));
		return new Outcome(scenario, log, facts);
	}

	// --- Concurrent approval ------------------------------------------------------------------

	/**
	 * An order above the approval limit is written and submitted in the name of the sales member,
	 * then the caller approves it {@code attempts} times at the same instant, each attempt on its
	 * own thread and in its own transaction, as that many browser tabs would. One wins; the others
	 * are told the order has changed. Stock is reserved once and the audit trail holds one approval.
	 */
	public Outcome concurrentApproval(int attempts) {
		requireDemoTenant();
		TenantContext.Scope caller = TenantContext.required();
		UUID tenantId = caller.tenantId();
		UUID sales = transactions.execute(tx -> jdbc.queryForList(
				"SELECT user_id FROM memberships WHERE tenant_id = ? AND role = 'SALES' AND user_id <> ? ORDER BY created_at LIMIT 1", UUID.class,
				tenantId, caller.userId())).stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "NO_SALES_MEMBER", "The tenant has no sales member to write the order"));
		// The item with the most free stock, and enough of it to pass the approval limit.
		Map<String, Object> pick = transactions.execute(tx -> jdbc.queryForList("""
				SELECT b.item_id, b.warehouse_id, i.sku, i.unit_price, b.on_hand - b.reserved AS free, t.order_approval_limit AS approval_limit,
				       t.tax_rate_bps,
				       (SELECT c.id FROM customers c WHERE c.tenant_id = t.id AND c.status = 'ACTIVE' ORDER BY c.credit_limit DESC, c.code LIMIT 1) AS customer_id
				FROM stock_balances b JOIN items i ON i.tenant_id = b.tenant_id AND i.id = b.item_id JOIN tenants t ON t.id = b.tenant_id
				WHERE b.tenant_id = ? AND i.status = 'ACTIVE' AND i.unit_price > 0
				ORDER BY (b.on_hand - b.reserved) * i.unit_price DESC LIMIT 1""", tenantId)).stream().findFirst().orElse(null);
		if (pick == null || pick.get("customer_id") == null) {
			throw new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_ORDER", "The tenant needs a customer and an item in stock");
		}
		long price = ((Number) pick.get("unit_price")).longValue();
		long quantity = ((Number) pick.get("approval_limit")).longValue() / price + 1;

		List<String> log = new ArrayList<>();
		SalesOrderService.Order pending = as(tenantId, sales, () -> {
			UUID id = orders.create(new SalesOrderService.Draft((UUID) pick.get("customer_id"), (UUID) pick.get("warehouse_id"),
					"Demo scenario: written in the name of the sales member to show concurrent approval",
					List.of(new SalesOrderService.LineRequest((UUID) pick.get("item_id"), quantity))));
			return orders.submit(id, orders.get(id).version());
		});
		log.add("Order " + pending.orderNo() + " for " + quantity + " x " + pick.get("sku") + " (total " + pending.total()
				+ ") was submitted and is " + pending.status());
		if (pending.status() != SalesOrderService.OrderStatus.PENDING_APPROVAL) {
			throw new ApiException(HttpStatus.CONFLICT, "NO_APPROVAL_NEEDED", "The order did not need approval; raise nothing and try again");
		}

		int count = Math.max(2, Math.min(attempts, 10));
		CountDownLatch start = new CountDownLatch(1);
		List<String> results = new ArrayList<>();
		ExecutorService pool = Executors.newFixedThreadPool(count);
		try {
			List<Future<String>> futures = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				Callable<String> attempt = () -> {
					start.await();
					try {
						return as(tenantId, caller.userId(), () -> "approved, order is " + orders.approve(pending.id(), pending.version()).status());
					} catch (ApiException e) {
						return "refused: " + e.status().value() + " " + e.code();
					}
				};
				futures.add(pool.submit(attempt));
			}
			start.countDown();
			for (Future<String> future : futures) {
				results.add(future.get(60, TimeUnit.SECONDS));
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		} catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
			throw new IllegalStateException("An approval attempt did not finish", e);
		} finally {
			pool.shutdownNow();
		}
		for (int i = 0; i < results.size(); i++) {
			log.add("Approval attempt " + (i + 1) + ": " + results.get(i));
		}
		Map<String, Object> facts = new LinkedHashMap<>();
		facts.put("orderId", pending.id());
		facts.put("orderNo", pending.orderNo());
		facts.put("attempts", count);
		facts.put("approved", results.stream().filter(result -> result.startsWith("approved")).count());
		facts.put("refused", results.stream().filter(result -> result.startsWith("refused")).count());
		transactions.executeWithoutResult(tx -> {
			facts.put("approvalAuditRows", jdbc.queryForObject("""
					SELECT count(*) FROM audit_log WHERE tenant_id = ? AND target_type = 'SALES_ORDER' AND target_id = ? AND action = 'ORDER_APPROVED'""",
					Long.class, tenantId, pending.id().toString()));
			facts.put("reservedQuantity", jdbc.queryForObject(
					"SELECT coalesce(sum(reserved_qty), 0) FROM sales_order_lines WHERE tenant_id = ? AND order_id = ?", Long.class, tenantId,
					pending.id()));
			facts.put("reserveMovements", jdbc.queryForObject("""
					SELECT count(*) FROM stock_movements WHERE tenant_id = ? AND type = 'RESERVE' AND reference_type = 'SALES_ORDER'
					    AND reference_id = ?""", Long.class, tenantId, pending.orderNo()));
			facts.put("orderStatus", jdbc.queryForObject("SELECT status FROM sales_orders WHERE tenant_id = ? AND id = ?", String.class, tenantId,
					pending.id()));
		});
		log.add("Order is " + facts.get("orderStatus") + ": " + facts.get("approvalAuditRows") + " approval in the audit trail, "
				+ facts.get("reservedQuantity") + " reserved by " + facts.get("reserveMovements") + " stock movement(s)");
		return new Outcome("concurrent-approval", log, facts);
	}

	/** Runs the work as the given member of the tenant, on whatever thread this is, and puts back what was there. */
	private static <T> T as(UUID tenantId, UUID userId, java.util.function.Supplier<T> work) {
		TenantContext.Scope before = TenantContext.current();
		TenantContext.set(tenantId, userId);
		try {
			return work.get();
		} finally {
			if (before == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(before.tenantId(), before.userId());
			}
		}
	}
}