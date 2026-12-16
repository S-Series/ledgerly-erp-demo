package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import ledgerly.ledger.Ledger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;

/**
 * Twenty callers at once, on everything in billing and collection where a duplicate or a race
 * could put money or a document in the wrong place. Every test starts its callers together
 * behind a latch and then checks two things: what each caller was told, and what the database
 * holds afterwards.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BillingConcurrencyIntegrationTest extends BillingTestSupport {
	private static Tenant shared;

	synchronized Tenant tenant() {
		if (shared == null) {
			shared = newTenant();
		}
		return shared;
	}

	long sql(Tenant tenant, String sql, Object... args) {
		return scoped(tenant, () -> jdbc.queryForObject(sql, Long.class, args));
	}

	/** Shipped and invoiced orders of {@code quantity} units each, prepared side by side to keep the test short. */
	List<Reply> invoices(World world, UUID item, int count, long quantity) throws Exception {
		receive(world, item, count * quantity);
		return race(count, () -> invoice(world, shipOrder(world, item, quantity)));
	}

	/** Several workers at once, the way several application instances would poll the same inbox. */
	void runWorkers(int count) throws Exception {
		race(count, () -> {
			worker.runOnce();
			return null;
		});
	}

	// --- Collection ---------------------------------------------------------------------------

	@Test
	void twentyIdenticalBankNotificationsBecomeOneEventOneReceiptAndOneEntry() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 10)); // 11,000
		String eventId = unique("EV");
		String body = depositBody(eventId, t.accountNo(), 11_000, invoice.text("invoiceNo"), Ledger.today());

		List<Reply> replies = race(RACERS, () -> notify(body));

		assertThat(replies).allMatch(r -> r.status() == 200);
		assertThat(replies).filteredOn(r -> r.text("status").equals("STORED")).hasSize(1);
		assertThat(replies).filteredOn(r -> r.text("status").equals("DUPLICATE")).hasSize(RACERS - 1);
		runWorkers(RACERS);
		assertThat(awaitEvent(eventId)).isEqualTo("PROCESSED");
		runWorkers(RACERS);

		assertThat(sql(t, "SELECT count(*) FROM bank_events WHERE event_id = ?", eventId)).isEqualTo(1);
		assertThat(eventStatus(eventId)).containsEntry("conflicting", false).containsEntry("attempts", 1);
		List<UUID> receipts = receiptIds(t, eventId);
		assertThat(receipts).hasSize(1);
		Reply receipt = receipt(t, receipts.get(0));
		assertThat(receipt.number("amount")).isEqualTo(11_000);
		assertThat(entries(t, "RECEIPT", receipt.text("receiptNo"))).hasSize(1);
		Reply paid = invoiceById(t, invoice.id());
		assertThat(paid.text("status")).isEqualTo("PAID");
		assertThat(paid.number("paidAmount")).isEqualTo(11_000);
		assertThat(paid.body().get("applications")).hasSize(1);
		assertReconciled(t);
	}

	@Test
	void twentyDepositsForOneInvoicePayItExactlyOnceAndTheRestStaysUnapplied() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 10)); // 11,000

		// Twenty different deposits, each for the whole invoice, arrive and are booked at the same time.
		List<String> eventIds = race(RACERS, () -> deposit(t, 11_000, invoice.text("invoiceNo")));
		runWorkers(RACERS);
		for (String eventId : eventIds) {
			assertThat(awaitEvent(eventId)).isEqualTo("PROCESSED");
		}

		Reply paid = invoiceById(t, invoice.id());
		assertThat(paid.text("status")).isEqualTo("PAID");
		assertThat(paid.number("paidAmount")).as("applied total is the invoice total, not a won more").isEqualTo(11_000);
		assertThat(paid.number("openAmount")).as("receivable never below zero").isZero();
		assertThat(sql(t, "SELECT coalesce(sum(amount), 0) FROM receipt_applications WHERE invoice_id = ?", invoice.id())).isEqualTo(11_000);
		long applied = 0;
		long unapplied = 0;
		for (String eventId : eventIds) {
			List<UUID> ids = receiptIds(t, eventId);
			assertThat(ids).hasSize(1);
			Reply receipt = receipt(t, ids.get(0));
			assertThat(receipt.number("amount")).isEqualTo(11_000);
			applied += receipt.number("appliedAmount");
			unapplied += receipt.number("unappliedAmount");
			List<JsonNode> booked = entries(t, "RECEIPT", receipt.text("receiptNo"));
			assertThat(booked).hasSize(1);
			assertBalanced(booked);
			assertThat(movement(booked.get(0), Ledger.CASH)).isEqualTo(11_000);
			assertThat(movement(booked.get(0), Ledger.RECEIVABLE)).isEqualTo(-receipt.number("appliedAmount"));
			assertThat(movement(booked.get(0), Ledger.ADVANCES)).isEqualTo(-receipt.number("unappliedAmount"));
		}
		assertThat(applied).isEqualTo(11_000);
		assertThat(unapplied).as("the other nineteen payments are the customer's credit").isEqualTo(19 * 11_000L);
		assertReconciled(t);
	}

	@Test
	void oneReceiptAppliedToOneInvoiceByTwentyCallsIsAppliedOnce() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		List<Reply> invoices = invoices(world, item, 2, 10); // 11,000 each

		// The same request twenty times under one key: one application, nineteen replays of it.
		Reply first = bookedDeposit(t, 11_000, null);
		String key = key();
		List<Reply> sameKey = race(RACERS, () -> apply(t, first.id(), invoices.get(0).id(), 11_000, key));
		assertThat(count(sameKey, 201)).isEqualTo(1);
		assertThat(count(sameKey, 200)).isEqualTo(RACERS - 1);
		assertThat(sql(t, "SELECT count(*) FROM receipt_applications WHERE receipt_id = ?", first.id())).isEqualTo(1);
		assertThat(receipt(t, first.id()).number("appliedAmount")).isEqualTo(11_000);
		assertThat(invoiceById(t, invoices.get(0).id()).text("status")).isEqualTo("PAID");
		assertThat(entries(t, "RECEIPT", first.text("receiptNo"))).hasSize(2);

		// Twenty people press the button, each request with its own key: the receipt has money for one of them.
		Reply second = bookedDeposit(t, 5_000, null);
		List<Reply> differentKeys = race(RACERS, () -> apply(t, second.id(), invoices.get(1).id(), 5_000, key()));
		assertThat(count(differentKeys, 201)).isEqualTo(1);
		assertThat(count(differentKeys, 409, "EXCEEDS_UNAPPLIED")).isEqualTo(RACERS - 1);
		assertThat(sql(t, "SELECT count(*) FROM receipt_applications WHERE receipt_id = ?", second.id())).isEqualTo(1);
		Reply spent = receipt(t, second.id());
		assertThat(List.of(spent.number("appliedAmount"), spent.number("unappliedAmount"))).containsExactly(5_000L, 0L);
		Reply partly = invoiceById(t, invoices.get(1).id());
		assertThat(partly.text("status")).isEqualTo("PARTIALLY_PAID");
		assertThat(partly.number("paidAmount")).isEqualTo(5_000);
		assertThat(entries(t, "RECEIPT", second.text("receiptNo"))).hasSize(2);
		assertReconciled(t);
	}

	@Test
	void oneReceiptSpreadOverTwentyInvoicesNeverAppliesMoreThanItHolds() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		List<Reply> invoices = invoices(world, newItem(t, 1_000), RACERS, 1); // twenty invoices of 1,100 = 22,000
		Reply receipt = bookedDeposit(t, 10_000, null);

		List<Reply> replies = race(invoices.stream()
				.<Callable<Reply>>map(invoice -> () -> apply(t, receipt.id(), invoice.id(), 1_100, key())).toList());

		// 10,000 pays nine invoices of 1,100; the tenth would need 100 more than is left.
		assertThat(count(replies, 201)).isEqualTo(9);
		assertThat(count(replies, 409, "EXCEEDS_UNAPPLIED")).isEqualTo(RACERS - 9);
		Reply after = receipt(t, receipt.id());
		assertThat(List.of(after.number("appliedAmount"), after.number("unappliedAmount"))).containsExactly(9_900L, 100L);
		assertThat(after.text("status")).isEqualTo("PARTIALLY_APPLIED");
		assertThat(sql(t, "SELECT coalesce(sum(amount), 0) FROM receipt_applications WHERE receipt_id = ?", receipt.id())).isEqualTo(9_900);
		long paid = 0;
		for (Reply invoice : invoices) {
			Reply now = invoiceById(t, invoice.id());
			assertThat(now.number("paidAmount")).isIn(0L, 1_100L);
			assertThat(now.text("status")).isEqualTo(now.number("paidAmount") == 0 ? "OPEN" : "PAID");
			paid += now.number("paidAmount");
		}
		assertThat(paid).isEqualTo(9_900);
		List<JsonNode> booked = entries(t, "RECEIPT", receipt.text("receiptNo"));
		assertThat(booked).hasSize(10);
		assertBalanced(booked);
		assertThat(booked.stream().mapToLong(e -> movement(e, Ledger.ADVANCES)).sum()).isEqualTo(-100);
		assertReconciled(t);
	}

	@Test
	void twentyConcurrentInvoicesPaidByTwentyReceiptsNeverOverApplyOne() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 10)); // 11,000
		// Twenty receipts of 1,000 without a reference, matched by hand to the same invoice at the same moment.
		List<Reply> receipts = race(RACERS, () -> bookedDeposit(t, 1_000, null));

		List<Reply> replies = race(receipts.stream()
				.<Callable<Reply>>map(receipt -> () -> apply(t, receipt.id(), invoice.id(), 1_000, key())).toList());

		assertThat(count(replies, 201)).isEqualTo(11);
		assertThat(count(replies, 409, "EXCEEDS_OPEN_AMOUNT")).isEqualTo(RACERS - 11);
		Reply paid = invoiceById(t, invoice.id());
		assertThat(paid.text("status")).isEqualTo("PAID");
		assertThat(paid.number("paidAmount")).isEqualTo(11_000);
		long unapplied = 0;
		for (Reply receipt : receipts) {
			unapplied += receipt(t, receipt.id()).number("unappliedAmount");
		}
		assertThat(unapplied).as("the rest stays unapplied").isEqualTo(9_000);
		assertReconciled(t);
	}

	@Test
	void twentyReversalsOfOneReceiptPostOneReversalAndReopenTheInvoiceOnce() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 10));
		Reply receipt = bookedDeposit(t, 11_000, invoice.text("invoiceNo"));
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");

		List<Reply> replies = race(RACERS, () -> call("POST", "/api/receipts/" + receipt.id() + "/reverse", login(t.accounting()),
				"{\"reason\":\"deposit bounced\"}"));

		assertThat(count(replies, 200)).isEqualTo(1);
		assertThat(count(replies, 409, "RECEIPT_ALREADY_REVERSED")).isEqualTo(RACERS - 1);
		List<JsonNode> booked = entries(t, "RECEIPT", receipt.text("receiptNo"));
		assertThat(booked).hasSize(2);
		assertBalanced(booked);
		assertThat(booked).filteredOn(e -> !e.get("reversesEntryId").isNull()).hasSize(1);
		for (String account : List.of(Ledger.CASH, Ledger.RECEIVABLE, Ledger.ADVANCES)) {
			assertThat(booked.stream().mapToLong(e -> movement(e, account)).sum()).as(account).isZero();
		}
		Reply reopened = invoiceById(t, invoice.id());
		assertThat(reopened.text("status")).isEqualTo("OPEN");
		assertThat(reopened.number("paidAmount")).isZero();
		assertThat(sql(t, "SELECT count(*) FROM receipt_applications WHERE receipt_id = ?", receipt.id())).isEqualTo(2);
		assertThat(sql(t, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'RECEIPT_REVERSED' AND target_id = ?",
				t.id(), receipt.text("id"))).isEqualTo(1);
		assertThat(receipt(t, receipt.id()).text("status")).isEqualTo("REVERSED");
		assertReconciled(t);
	}

	// --- Billing ------------------------------------------------------------------------------

	@Test
	void twentyInvoiceRequestsForOneOrderPostOneInvoiceAndNumbersHaveNoGaps() throws Exception {
		Tenant t = newTenant(); // its own tenant, so that every invoice number of the tenant can be checked
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, 30);
		UUID differentKeys = shipOrder(world, item, 10);
		UUID sameKey = shipOrder(world, item, 10);

		// Twenty people press "create invoice" for the same order: one invoice, nineteen clear refusals.
		List<Reply> replies = race(RACERS, () -> invoice(world, differentKeys, key(), null));
		assertThat(count(replies, 201)).isEqualTo(1);
		assertThat(count(replies, 409, "NOTHING_TO_INVOICE")).isEqualTo(RACERS - 1);
		assertThat(sql(t, "SELECT count(*) FROM invoices WHERE order_id = ?", differentKeys)).isEqualTo(1);
		assertThat(scoped(t, () -> jdbc.queryForMap(
				"SELECT shipped_qty, invoiced_qty FROM sales_order_lines WHERE tenant_id = ? AND order_id = ?", t.id(), differentKeys)))
				.containsEntry("shipped_qty", 10L).containsEntry("invoiced_qty", 10L);

		// One request repeated twenty times under one key: one invoice, and everyone gets that same invoice.
		String key = key();
		List<Reply> repeated = race(RACERS, () -> invoice(world, sameKey, key, null));
		assertThat(count(repeated, 201)).isEqualTo(1);
		assertThat(count(repeated, 200)).isEqualTo(RACERS - 1);
		assertThat(repeated.stream().map(Reply::id).distinct()).hasSize(1);
		assertThat(sql(t, "SELECT count(*) FROM invoices WHERE order_id = ?", sameKey)).isEqualTo(1);

		// Ten more orders invoiced at the same moment: the refusals above used up no numbers, and these leave no gap.
		List<UUID> more = race(10, () -> shipOrder(world, item, 1));
		List<Reply> created = race(more.stream().<Callable<Reply>>map(id -> () -> invoice(world, id, key(), null)).toList());
		assertThat(count(created, 201)).isEqualTo(10);
		List<Long> numbers = scoped(t, () -> jdbc.queryForList(
				"SELECT right(invoice_no, 6)::bigint FROM invoices WHERE tenant_id = ? ORDER BY 1", Long.class, t.id()));
		assertThat(numbers).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L);
		assertThat(sql(t, "SELECT count(*) FROM journal_entries WHERE tenant_id = ? AND source_type = 'INVOICE'", t.id())).isEqualTo(12);
		assertReconciled(t);
	}

	@Test
	void twentyVoidsAndReturnsOfOneInvoiceLeaveOneCreditNote() throws Exception {
		Tenant t = tenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, 20);

		// Twenty voids of the same invoice.
		Reply voided = invoice(world, shipOrder(world, item, 10));
		List<Reply> voids = race(RACERS, () -> call("POST", "/api/invoices/" + voided.id() + "/void", login(t.accounting()),
				"{\"reason\":\"issued by mistake\"}"));
		assertThat(count(voids, 200)).isEqualTo(1);
		assertThat(count(voids, 409, "INVOICE_ALREADY_VOID")).isEqualTo(RACERS - 1);
		assertThat(sql(t, "SELECT count(*) FROM credit_notes WHERE invoice_id = ?", voided.id())).isEqualTo(1);
		Reply after = invoiceById(t, voided.id());
		assertThat(after.text("status")).isEqualTo("VOID");
		assertThat(after.number("creditedAmount")).isEqualTo(after.number("total"));
		assertThat(entries(t, "CREDIT_NOTE", after.body().get("creditNotes").get(0).get("creditNo").asString())).hasSize(1);

		// Ten voids race ten returns of everything that shipped. Whichever comes first credits the invoice in
		// full; no second credit note can follow it, and only one return can take the goods back.
		Reply order = submittedOrder(world, item, 10);
		Reply shipment = ship(world, order.id(), 10);
		Reply contested = invoice(world, order.id());
		List<Callable<Reply>> tasks = new ArrayList<>();
		for (int i = 0; i < RACERS / 2; i++) {
			tasks.add(() -> call("POST", "/api/invoices/" + contested.id() + "/void", login(t.accounting()), "{\"reason\":\"issued by mistake\"}"));
			tasks.add(() -> returnGoods(world, shipment, 10, key()));
		}
		List<Reply> replies = race(tasks);

		assertThat(replies).allMatch(r -> r.status() == 200 || r.status() == 201 || r.status() == 409, "no deadlock, no server error");
		assertThat(count(replies, 201)).as("one return").isEqualTo(1);
		assertThat(count(replies, 409, "RETURN_EXCEEDS_SHIPPED")).isEqualTo(RACERS / 2 - 1);
		assertThat(count(replies, 200)).as("at most one void").isLessThanOrEqualTo(1);
		assertThat(sql(t, "SELECT count(*) FROM credit_notes WHERE invoice_id = ?", contested.id())).isEqualTo(1);
		Reply settled = invoiceById(t, contested.id());
		assertThat(settled.text("status")).isEqualTo("VOID");
		assertThat(settled.number("creditedAmount")).isEqualTo(settled.number("total"));
		Map<String, Object> line = scoped(t, () -> jdbc.queryForMap("""
				SELECT shipped_qty, returned_qty, invoiced_qty, credited_qty FROM sales_order_lines
				WHERE tenant_id = ? AND order_id = ?""", t.id(), order.id()));
		assertThat(line).containsEntry("shipped_qty", 10L).containsEntry("returned_qty", 10L);
		assertThat((Long) line.get("invoiced_qty") - (Long) line.get("credited_qty")).as("nothing is left standing on an invoice").isZero();
		refused(invoice(world, order.id(), key(), null), 409, "NOTHING_TO_INVOICE");
		assertReconciled(t);
	}

	// --- Ledger and period --------------------------------------------------------------------

	@Test
	void aPeriodCloseRacingWithTwentyPostingsLetsEachOneInOrRefusesIt() throws Exception {
		Tenant t = newTenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, RACERS + 1);
		List<UUID> orders = race(RACERS, () -> shipOrder(world, item, 1));
		YearMonth last = YearMonth.from(Ledger.today()).minusMonths(1);
		LocalDate lastMonth = last.atDay(20);
		String accounting = login(t.accounting());

		List<Callable<Reply>> tasks = new ArrayList<>();
		for (int i = 0; i < orders.size(); i++) {
			UUID orderId = orders.get(i);
			tasks.add(() -> invoice(world, orderId, key(), lastMonth));
			if (i == orders.size() / 2) {
				tasks.add(() -> call("POST", "/api/ledger/periods/" + last.getYear() + "/" + last.getMonthValue() + "/close", accounting,
						"{\"reason\":\"month end\"}"));
			}
		}
		List<Reply> replies = race(tasks);

		Reply close = replies.remove(orders.size() / 2 + 1);
		assertThat(close.status()).as(String.valueOf(close.body())).isEqualTo(200);
		long posted = count(replies, 201);
		assertThat(posted + count(replies, 409, "PERIOD_CLOSED")).as("every posting is either in or refused").isEqualTo(RACERS);
		// What got in is in the closed month, whole and balanced, and was written before the month was closed.
		String inPeriod = "tenant_id = ? AND entry_date >= ? AND entry_date <= ?";
		assertThat(sql(t, "SELECT count(*) FROM journal_entries WHERE " + inPeriod, t.id(), last.atDay(1), last.atEndOfMonth())).isEqualTo(posted);
		assertThat(sql(t, "SELECT count(*) FROM invoices WHERE tenant_id = ?", t.id())).isEqualTo(posted);
		assertThat(sql(t, """
				SELECT count(*) FROM journal_entries e JOIN fiscal_periods p ON p.tenant_id = e.tenant_id
				WHERE e.tenant_id = ? AND e.entry_date >= ? AND e.entry_date <= ? AND e.created_at > p.closed_at""",
				t.id(), last.atDay(1), last.atEndOfMonth())).isZero();
		JsonNode trialBalance = ok(call("GET", "/api/ledger/trial-balance?year=" + last.getYear() + "&month=" + last.getMonthValue(),
				accounting, null)).body();
		assertThat(trialBalance.get("closed").asBoolean()).isTrue();
		assertThat(trialBalance.get("balanced").asBoolean()).isTrue();
		assertThat(trialBalance.get("periodDebit").asLong()).isEqualTo(posted * 1_100).isEqualTo(trialBalance.get("periodCredit").asLong());

		// Nothing gets into the month afterwards; the refused orders are invoiced in the open month instead.
		UUID late = shipOrder(world, item, 1);
		refused(invoice(world, late, key(), lastMonth), 409, "PERIOD_CLOSED");
		for (int i = 0; i < replies.size(); i++) {
			if (replies.get(i).status() == 409) {
				created(invoice(world, orders.get(i), key(), null));
			}
		}
		assertThat(sql(t, "SELECT count(*) FROM journal_entries WHERE " + inPeriod, t.id(), last.atDay(1), last.atEndOfMonth())).isEqualTo(posted);
		assertThat(sql(t, "SELECT count(*) FROM invoices WHERE tenant_id = ?", t.id())).isEqualTo(RACERS);
		assertReconciled(t);
	}

	@Test
	void twentyClosesOfOnePeriodCloseItOnce() throws Exception {
		Tenant t = newTenant();
		YearMonth last = YearMonth.from(Ledger.today()).minusMonths(1);
		String accounting = login(t.accounting());
		String admin = login(t.admin());

		List<Callable<Reply>> tasks = new ArrayList<>();
		for (int i = 0; i < RACERS; i++) {
			String cookie = i % 2 == 0 ? accounting : admin;
			tasks.add(() -> call("POST", "/api/ledger/periods/" + last.getYear() + "/" + last.getMonthValue() + "/close", cookie,
					"{\"reason\":\"month end\"}"));
		}
		List<Reply> replies = race(tasks);

		assertThat(count(replies, 200)).isEqualTo(1);
		assertThat(count(replies, 409, "PERIOD_ALREADY_CLOSED")).isEqualTo(RACERS - 1);
		assertThat(sql(t, "SELECT count(*) FROM fiscal_periods WHERE tenant_id = ?", t.id())).isEqualTo(1);
		assertThat(sql(t, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'PERIOD_CLOSED'", t.id())).isEqualTo(1);
		Reply winner = replies.stream().filter(r -> r.status() == 200).findFirst().orElseThrow();
		assertThat(scoped(t, () -> jdbc.queryForObject("SELECT closed_by FROM fiscal_periods WHERE tenant_id = ?", UUID.class, t.id())))
				.isEqualTo(UUID.fromString(winner.text("closedBy")));
	}
}
