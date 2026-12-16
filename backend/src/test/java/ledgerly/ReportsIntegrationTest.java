package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ledgerly.mockdata.MockDataGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;

/**
 * Each report is held against the ledger it summarises: receivables by age against account 1200,
 * stock against the stock movements, sales by month against the revenue, tax and cash accounts.
 * The figures to compare with are read straight from the tables as the owner role, so they do not
 * pass through the code under test. One tenant carries generated history, so that "as of a past
 * date" has a past to look at.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReportsIntegrationTest extends BillingTestSupport {
	private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Seoul"));
	/** The tests that write into the shared tenant, or compare two readings of it, take turns. */
	private static final String HISTORY = "reports-history-tenant";
	private static Tenant history;

	@Autowired MockDataGenerator generator;

	/** A tenant with eight months of generated history, made once for the class. */
	private Tenant history() throws Exception {
		synchronized (ReportsIntegrationTest.class) {
			if (history == null) {
				Tenant t = newTenant();
				asOwner(db -> {
					db.update("UPDATE tenants SET demo = true, order_approval_limit = 3000000 WHERE id = ?", t.id());
					db.update("INSERT INTO warehouses (tenant_id, code, name) VALUES (?, 'WH-MAIN', 'Main'), (?, 'WH-EAST', 'East')", t.id(), t.id());
					return null;
				});
				generator.generate("t-" + t.id().toString().substring(0, 8), new MockDataGenerator.Options(500, 30, 40, 8, 99L, TODAY));
				history = t;
			}
			return history;
		}
	}

	private long number(String sql, Object... args) {
		return asOwner(db -> db.queryForObject(sql, Long.class, args));
	}

	private Reply aging(Tenant tenant, LocalDate asOf) {
		return ok(call("GET", "/api/reports/ar-aging" + (asOf == null ? "" : "?asOf=" + asOf), login(tenant.accounting()), null));
	}

	private static long sum(JsonNode rows, String field) {
		long total = 0;
		for (JsonNode row : rows) {
			total += row.get(field).asLong();
		}
		return total;
	}

	// --- Receivables by age -------------------------------------------------------------------

	@Test
	@ResourceLock(HISTORY)
	void receivablesByAgeTieToTheReceivablesAccountOnAnyDay() throws Exception {
		Tenant t = history();
		// Today's documents through the services as well: a paid invoice, a reversed deposit, a void.
		World world = newWorld(t);
		Reply paid = invoice(world, shippedOrder(world, newItem(t, 7_000), 3));
		Reply deposit = bookedDeposit(t, paid.number("total"), paid.text("invoiceNo"));
		ok(call("POST", "/api/receipts/" + deposit.id() + "/reverse", login(t.accounting()), "{\"reason\":\"bounced\"}"));
		Reply voided = invoice(world, shippedOrder(world, newItem(t, 3_000), 2));
		ok(call("POST", "/api/invoices/" + voided.id() + "/void", login(t.accounting()), "{\"reason\":\"wrong entity\"}"));

		for (LocalDate asOf : List.of(TODAY, TODAY.minusDays(1), TODAY.minusDays(17), TODAY.minusDays(45), TODAY.minusDays(100),
				TODAY.minusDays(180), TODAY.minusMonths(7).withDayOfMonth(1), TODAY.minusYears(2))) {
			JsonNode report = aging(t, asOf).body();
			long ledger = number("""
					SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l JOIN journal_entries e ON e.id = l.entry_id
					WHERE l.tenant_id = ? AND l.account_code = '1200' AND e.entry_date <= ?""", t.id(), asOf);
			assertThat(report.get("total").asLong()).as("receivables as of %s", asOf).isEqualTo(ledger);
			assertThat(report.get("ledgerBalance").asLong()).isEqualTo(ledger);
			assertThat(report.get("difference").asLong()).isZero();
			// The columns add up across and down.
			assertThat(sum(report.get("customers"), "total")).isEqualTo(ledger);
			for (JsonNode row : report.get("customers")) {
				assertThat(row.get("current").asLong() + row.get("days1to30").asLong() + row.get("days31to60").asLong()
						+ row.get("days61to90").asLong() + row.get("over90").asLong()).isEqualTo(row.get("total").asLong());
			}
			assertThat(report.get("current").asLong() + report.get("days1to30").asLong() + report.get("days31to60").asLong()
					+ report.get("days61to90").asLong() + report.get("over90").asLong()).isEqualTo(ledger);
		}
		// Today the report is also what the invoices say they are still owed, customer by customer.
		JsonNode now = aging(t, null).body();
		assertThat(now.get("asOf").asString()).isEqualTo(TODAY.toString());
		assertThat(now.get("total").asLong()).isPositive()
				.isEqualTo(number("SELECT sum(total - paid_amount - credited_amount) FROM invoices WHERE tenant_id = ?", t.id()));
		List<Map<String, Object>> perCustomer = asOwner(db -> db.queryForList("""
				SELECT customer_id::text AS id, sum(total - paid_amount - credited_amount) AS open FROM invoices WHERE tenant_id = ?
				GROUP BY customer_id HAVING sum(total - paid_amount - credited_amount) <> 0""", t.id()));
		assertThat(now.get("customers")).hasSize(perCustomer.size());
		for (Map<String, Object> expected : perCustomer) {
			assertThat(now.get("customers")).anySatisfy(row -> {
				assertThat(row.get("customerId").asString()).isEqualTo(expected.get("id"));
				assertThat(row.get("total").asLong()).isEqualTo(((Number) expected.get("open")).longValue());
			});
		}
		// Before the first document there is nothing, and the past holds overdue money.
		assertThat(aging(t, TODAY.minusYears(2)).body().get("total").asLong()).isZero();
		assertThat(now.get("days1to30").asLong() + now.get("days31to60").asLong() + now.get("days61to90").asLong()
				+ now.get("over90").asLong()).isPositive();
	}

	@Test
	void anInvoiceSitsInTheColumnOfItsDueDateAndMovesWithTheDate() {
		Tenant t = newTenant();
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		// Default terms are 30 days, so an invoice dated 45 days ago has been due for 15.
		int[] daysAgo = {10, 45, 75, 105, 200};
		Reply oldest = null;
		for (int i = 0; i < daysAgo.length; i++) {
			oldest = created(invoice(world, shippedOrder(world, item, i + 1), key(), TODAY.minusDays(daysAgo[i])));
			assertThat(oldest.text("dueDate")).isEqualTo(TODAY.minusDays(daysAgo[i]).plusDays(30).toString());
		}
		JsonNode today = aging(t, null).body();
		assertThat(today.get("customers")).hasSize(1);
		JsonNode row = today.get("customers").get(0);
		assertThat(row.get("customerId").asString()).isEqualTo(world.customerId().toString());
		assertThat(row.get("invoices").asInt()).isEqualTo(5);
		assertThat(row.get("oldestDueDate").asString()).isEqualTo(TODAY.minusDays(170).toString());
		assertThat(List.of(row.get("current").asLong(), row.get("days1to30").asLong(), row.get("days31to60").asLong(),
				row.get("days61to90").asLong(), row.get("over90").asLong())).containsExactly(1_100L, 2_200L, 3_300L, 4_400L, 5_500L);
		assertThat(today.get("total").asLong()).isEqualTo(16_500L);
		assertThat(today.get("difference").asLong()).isZero();

		// Part of the oldest is paid today: it is gone today and still owed yesterday.
		bookedDeposit(t, 1_000, oldest.text("invoiceNo"));
		assertThat(aging(t, null).body().get("customers").get(0).get("over90").asLong()).isEqualTo(4_500L);
		JsonNode yesterday = aging(t, TODAY.minusDays(1)).body();
		assertThat(yesterday.get("over90").asLong()).isEqualTo(5_500L);
		assertThat(yesterday.get("difference").asLong()).isZero();

		// Fifty days ago two of the invoices did not exist yet and the others were younger.
		JsonNode past = aging(t, TODAY.minusDays(50)).body();
		assertThat(List.of(past.get("current").asLong(), past.get("days1to30").asLong(), past.get("days31to60").asLong(),
				past.get("days61to90").asLong(), past.get("over90").asLong())).containsExactly(3_300L, 4_400L, 0L, 0L, 5_500L);
		assertThat(past.get("difference").asLong()).isZero();
		refused(call("GET", "/api/reports/ar-aging?asOf=yesterday", login(t.accounting()), null), 400, "INVALID_REQUEST");
	}

	// --- Stock --------------------------------------------------------------------------------

	@Test
	@ResourceLock(HISTORY)
	void stockQuantitiesAreWhatTheMovementsAddUpToAndTheValueIsQuantityTimesStandardCost() throws Exception {
		Tenant t = history();
		String warehouse = login(t.warehouse());
		JsonNode report = ok(call("GET", "/api/reports/stock", warehouse, null)).body();
		assertThat(report.get("method").asString()).isEqualTo("STANDARD_COST");

		// The stock ledger, item by item, without looking at the balances table.
		List<Map<String, Object>> ledger = asOwner(db -> db.queryForList("""
				SELECT i.sku, i.standard_cost, i.unit_price,
				       sum(CASE m.type WHEN 'SHIPMENT' THEN -m.quantity WHEN 'RESERVE' THEN 0 WHEN 'RELEASE' THEN 0 ELSE m.quantity END) AS on_hand,
				       sum(CASE m.type WHEN 'RESERVE' THEN m.quantity WHEN 'RELEASE' THEN -m.quantity WHEN 'SHIPMENT' THEN -m.quantity ELSE 0 END) AS reserved
				FROM stock_movements m JOIN items i ON i.id = m.item_id WHERE m.tenant_id = ? GROUP BY i.sku, i.standard_cost, i.unit_price
				HAVING sum(CASE m.type WHEN 'SHIPMENT' THEN -m.quantity WHEN 'RESERVE' THEN 0 WHEN 'RELEASE' THEN 0 ELSE m.quantity END) <> 0
				ORDER BY i.sku""", t.id()));
		assertThat(report.get("items")).hasSize(ledger.size());
		long value = 0;
		long sale = 0;
		long onHand = 0;
		for (int i = 0; i < ledger.size(); i++) {
			Map<String, Object> expected = ledger.get(i);
			JsonNode row = report.get("items").get(i);
			long quantity = ((Number) expected.get("on_hand")).longValue();
			assertThat(row.get("sku").asString()).isEqualTo(expected.get("sku"));
			assertThat(row.get("onHand").asLong()).as("on hand of %s", expected.get("sku")).isEqualTo(quantity);
			assertThat(row.get("reserved").asLong()).isEqualTo(((Number) expected.get("reserved")).longValue());
			assertThat(row.get("available").asLong()).isEqualTo(quantity - ((Number) expected.get("reserved")).longValue());
			assertThat(row.get("costValue").asLong()).isEqualTo(quantity * ((Number) expected.get("standard_cost")).longValue());
			onHand += quantity;
			value += quantity * ((Number) expected.get("standard_cost")).longValue();
			sale += quantity * ((Number) expected.get("unit_price")).longValue();
		}
		assertThat(report.get("onHand").asLong()).isEqualTo(onHand).isPositive();
		assertThat(report.get("costValue").asLong()).isEqualTo(value).isPositive();
		assertThat(report.get("saleValue").asLong()).isEqualTo(sale).isGreaterThan(value);

		// The warehouses add up to the whole, and a receipt moves the report by exactly its quantity.
		List<String> warehouses = asOwner(db -> db.queryForList("SELECT id::text FROM warehouses WHERE tenant_id = ?", String.class, t.id()));
		long split = 0;
		for (String id : warehouses) {
			split += ok(call("GET", "/api/reports/stock?warehouseId=" + id, warehouse, null)).body().get("costValue").asLong();
		}
		assertThat(split).isEqualTo(value);

		World world = newWorld(t);
		UUID item = newItem(t, 2_500);
		receive(world, item, 40);
		JsonNode after = ok(call("GET", "/api/reports/stock", warehouse, null)).body();
		assertThat(after.get("onHand").asLong()).isEqualTo(onHand + 40);
		// Nothing sets a standard cost for an item made by hand, so it adds quantity and no value, and the report says so.
		assertThat(after.get("costValue").asLong()).isEqualTo(value);
		assertThat(after.get("itemsWithoutCost").asInt()).isEqualTo(report.get("itemsWithoutCost").asInt() + 1);
		assertThat(after.get("saleValue").asLong()).isEqualTo(sale + 40 * 2_500L);
		JsonNode one = ok(call("GET", "/api/reports/stock?warehouseId=" + world.warehouseId(), warehouse, null)).body();
		assertThat(one.get("items")).hasSize(1);
		assertThat(one.get("items").get(0).get("onHand").asLong()).isEqualTo(40);
	}

	// --- Sales by month -----------------------------------------------------------------------

	@Test
	@ResourceLock(HISTORY)
	void salesByMonthAreWhatTheRevenueTaxAndCashAccountsMovedInThatMonth() throws Exception {
		Tenant t = history();
		String accounting = login(t.accounting());
		YearMonth to = YearMonth.from(TODAY);
		YearMonth from = to.minusMonths(11);
		JsonNode report = ok(call("GET", "/api/reports/monthly-sales", accounting, null)).body();
		assertThat(report.get("from").asString()).isEqualTo(from.toString());
		assertThat(report.get("to").asString()).isEqualTo(to.toString());
		assertThat(report.get("months")).hasSize(12);

		List<Map<String, Object>> ledger = asOwner(db -> db.queryForList("""
				SELECT to_char(e.entry_date, 'YYYY-MM') AS month,
				       sum(CASE WHEN l.account_code IN ('4100', '2100', '4190') THEN l.credit - l.debit ELSE 0 END) AS billed,
				       sum(CASE WHEN l.account_code IN ('1100', '1150') THEN l.debit - l.credit ELSE 0 END) AS cash
				FROM journal_lines l JOIN journal_entries e ON e.id = l.entry_id WHERE l.tenant_id = ? GROUP BY 1""", t.id()));
		int compared = 0;
		for (JsonNode month : report.get("months")) {
			Map<String, Object> expected = ledger.stream().filter(row -> row.get("month").equals(month.get("month").asString())).findFirst()
					.orElse(Map.of("billed", 0L, "cash", 0L));
			assertThat(month.get("invoiced").asLong() - month.get("credited").asLong()).as("billed in %s", month.get("month"))
					.isEqualTo(((Number) expected.get("billed")).longValue());
			assertThat(month.get("collected").asLong() - month.get("collectionsReversed").asLong()).as("cash in %s", month.get("month"))
					.isEqualTo(((Number) expected.get("cash")).longValue());
			compared += month.get("invoiced").asLong() > 0 ? 1 : 0;
		}
		assertThat(compared).isGreaterThanOrEqualTo(8);
		// Nothing lies outside the twelve months, so the columns are the tenant's totals.
		assertThat(sum(report.get("months"), "orders")).isEqualTo(number("SELECT count(*) FROM sales_orders WHERE tenant_id = ? AND status <> 'CANCELLED'", t.id()));
		assertThat(sum(report.get("months"), "ordered")).isEqualTo(number("SELECT sum(total) FROM sales_orders WHERE tenant_id = ? AND status <> 'CANCELLED'", t.id()));
		assertThat(sum(report.get("months"), "shippedQuantity")).isEqualTo(number("SELECT sum(quantity) FROM shipment_lines WHERE tenant_id = ?", t.id()));
		assertThat(sum(report.get("months"), "shipped")).isEqualTo(number("""
				SELECT sum(sl.quantity * ol.unit_price) FROM shipment_lines sl JOIN sales_order_lines ol ON ol.id = sl.order_line_id
				WHERE sl.tenant_id = ?""", t.id()));
		assertThat(sum(report.get("months"), "returned")).isPositive().isEqualTo(number("""
				SELECT sum(rl.quantity * ol.unit_price) FROM sales_return_lines rl JOIN shipment_lines sl ON sl.id = rl.shipment_line_id
				JOIN sales_order_lines ol ON ol.id = sl.order_line_id WHERE rl.tenant_id = ?""", t.id()));
		assertThat(sum(report.get("months"), "invoices")).isEqualTo(number("SELECT count(*) FROM invoices WHERE tenant_id = ?", t.id()));

		// A narrower range is a slice of the same months.
		JsonNode slice = ok(call("GET", "/api/reports/monthly-sales?from=" + to.minusMonths(2) + "&to=" + to.minusMonths(1), accounting, null)).body();
		assertThat(slice.get("months")).hasSize(2);
		assertThat(slice.get("months").get(0)).isEqualTo(report.get("months").get(9));
		assertThat(slice.get("months").get(1)).isEqualTo(report.get("months").get(10));
		refused(call("GET", "/api/reports/monthly-sales?from=2026-05&to=2026-01", accounting, null), 400, "INVALID_RANGE");
		refused(call("GET", "/api/reports/monthly-sales?from=2020-01&to=2026-01", accounting, null), 400, "INVALID_RANGE");
		refused(call("GET", "/api/reports/monthly-sales?from=January", accounting, null), 400, "INVALID_REQUEST");
	}

	// --- Isolation and permissions ------------------------------------------------------------

	@Test
	void aTenantSeesOnlyItsOwnFiguresInEveryReport() throws Exception {
		Tenant full = history();
		Tenant other = newTenant();
		World world = newWorld(other);
		UUID item = newItem(other, 4_000);
		Reply invoice = invoice(world, shippedOrder(world, item, 5));
		receive(world, item, 7);

		JsonNode aging = aging(other, null).body();
		assertThat(aging.get("customers")).hasSize(1);
		assertThat(aging.get("total").asLong()).isEqualTo(invoice.number("total")).isEqualTo(22_000L);
		assertThat(aging.get("ledgerBalance").asLong()).isEqualTo(22_000L);

		JsonNode stock = ok(call("GET", "/api/reports/stock", login(other.warehouse()), null)).body();
		assertThat(stock.get("items")).hasSize(1);
		assertThat(stock.get("onHand").asLong()).isEqualTo(7);

		JsonNode sales = ok(call("GET", "/api/reports/monthly-sales", login(other.sales()), null)).body();
		assertThat(sum(sales.get("months"), "orders")).isEqualTo(1);
		assertThat(sum(sales.get("months"), "invoiced")).isEqualTo(22_000L);
		assertThat(sum(sales.get("months"), "collected")).isZero();

		// Another tenant's warehouse is not a warehouse here, and none of the other tenant's customers show up.
		String foreignWarehouse = asOwner(db -> db.queryForObject("SELECT id::text FROM warehouses WHERE tenant_id = ? LIMIT 1", String.class, full.id()));
		refused(call("GET", "/api/reports/stock?warehouseId=" + foreignWarehouse, login(other.warehouse()), null), 404, "NOT_FOUND");
		assertThat(aging(full, null).body().get("customers")).noneMatch(row -> row.get("customerId").asString().equals(world.customerId().toString()));
		assertThat(aging(full, null).body().get("total").asLong()).isNotEqualTo(22_000L);
	}

	@Test
	void eachReportIsReadByTheRolesThatOwnItsData() {
		Tenant t = newTenant();
		Map<String, List<Integer>> expected = Map.of(
				// ar-aging, stock, monthly-sales
				t.admin(), List.of(200, 200, 200),
				t.accounting(), List.of(200, 200, 200),
				t.sales(), List.of(403, 403, 200),
				t.warehouse(), List.of(403, 200, 403));
		List<String> paths = List.of("/api/reports/ar-aging", "/api/reports/stock", "/api/reports/monthly-sales");
		expected.forEach((email, statuses) -> {
			for (int i = 0; i < paths.size(); i++) {
				assertThat(call("GET", paths.get(i), login(email), null).status()).as("%s on %s", email, paths.get(i)).isEqualTo(statuses.get(i));
			}
		});
		for (String path : paths) {
			assertThat(call("GET", path, null, null).status()).isEqualTo(401);
		}
	}
}