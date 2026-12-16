package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;

/** The scripted demo scenarios: what each one proves, and that they stay inside demo tenants and with administrators. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DemoScenariosIntegrationTest extends BillingTestSupport {
	private static final List<String> SCENARIOS = List.of("bank-deposit", "duplicate-webhook", "concurrent-approval");

	private Tenant demoTenant(long approvalLimit) {
		Tenant t = newTenant();
		asOwner(db -> db.update("UPDATE tenants SET demo = true, order_approval_limit = ? WHERE id = ?", approvalLimit, t.id()));
		return t;
	}

	private long count(String sql, Object... args) {
		return asOwner(db -> db.queryForObject(sql, Long.class, args));
	}

	@Test
	void aDepositFromTheMockBankSettlesTheOldestOpenInvoice() {
		Tenant t = demoTenant(1_000_000_000L);
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 9_000), 2));
		String admin = login(t.admin());
		JsonNode status = ok(call("GET", "/api/demo", admin, null)).body();
		assertThat(status.get("demoTenant").asBoolean()).isTrue();
		assertThat(status.get("mockBank").asBoolean()).isTrue();

		JsonNode outcome = ok(call("POST", "/api/demo/scenarios/bank-deposit", admin, null)).body();
		JsonNode facts = outcome.get("facts");
		assertThat(facts.get("invoiceNo").asString()).isEqualTo(invoice.text("invoiceNo"));
		assertThat(facts.get("amount").asLong()).isEqualTo(19_800L);
		assertThat(facts.get("eventStatus").asString()).isEqualTo("PROCESSED");
		assertThat(facts.get("receipts").asInt()).isEqualTo(1);
		assertThat(facts.get("invoiceStatus").asString()).isEqualTo("PAID");
		assertThat(facts.get("invoiceOpen").asLong()).isZero();
		assertThat(outcome.get("log").size()).isGreaterThanOrEqualTo(4);
		assertThat(invoiceById(t, invoice.id()).text("status")).isEqualTo("PAID");
		assertReconciled(t);

		// Nothing is left to pay, and the scenario says so instead of inventing a deposit.
		refused(call("POST", "/api/demo/scenarios/bank-deposit", admin, null), 409, "NO_OPEN_INVOICE");
	}

	@Test
	void theSameNotificationDeliveredTwiceIsStoredAndBookedOnce() {
		Tenant t = demoTenant(1_000_000_000L);
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 5_000), 4));

		JsonNode facts = ok(call("POST", "/api/demo/scenarios/duplicate-webhook", login(t.admin()), null)).body().get("facts");
		assertThat(facts.get("deliveries").asInt()).isEqualTo(2);
		assertThat(facts.get("storedEvents").asInt()).isEqualTo(1);
		assertThat(facts.get("receipts").asInt()).isEqualTo(1);
		assertThat(facts.get("invoiceStatus").asString()).isEqualTo("PAID");
		assertThat(count("SELECT count(*) FROM receipts WHERE tenant_id = ?", t.id())).isEqualTo(1);
		assertThat(count("SELECT coalesce(sum(amount), 0) FROM receipt_applications WHERE tenant_id = ? AND invoice_id = ?", t.id(), invoice.id()))
				.isEqualTo(22_000L);
		assertReconciled(t);
	}

	@Test
	void ofSeveralApprovalsAtTheSameInstantExactlyOneWins() {
		Tenant t = demoTenant(50_000L);
		World world = newWorld(t);
		UUID item = newItem(t, 1_000);
		receive(world, item, 500);

		JsonNode outcome = ok(call("POST", "/api/demo/scenarios/concurrent-approval?attempts=6", login(t.admin()), null)).body();
		JsonNode facts = outcome.get("facts");
		assertThat(facts.get("attempts").asInt()).isEqualTo(6);
		assertThat(facts.get("approved").asInt()).isEqualTo(1);
		assertThat(facts.get("refused").asInt()).isEqualTo(5);
		assertThat(facts.get("approvalAuditRows").asInt()).isEqualTo(1);
		assertThat(facts.get("orderStatus").asString()).isEqualTo("CONFIRMED");
		// 51 units pass the limit of 50,000; they are reserved once, not six times.
		assertThat(facts.get("reservedQuantity").asLong()).isEqualTo(51);
		assertThat(facts.get("reserveMovements").asInt()).isEqualTo(1);

		Reply order = order(world, UUID.fromString(facts.get("orderId").asString()));
		assertThat(order.text("status")).isEqualTo("CONFIRMED");
		assertThat(order.text("createdBy")).isEqualTo(userId(t.sales()).toString());
		assertThat(order.text("approvedBy")).isEqualTo(userId(t.admin()).toString());
		assertThat(count("SELECT reserved FROM stock_balances WHERE tenant_id = ? AND item_id = ?", t.id(), item)).isEqualTo(51);
	}

	@Test
	void scenariosAreRefusedOutsideDemoTenantsAndForAnyoneButAnAdministrator() {
		Tenant plain = newTenant();
		World world = newWorld(plain);
		invoice(world, shippedOrder(world, newItem(plain, 1_000), 1));
		String admin = login(plain.admin());
		assertThat(ok(call("GET", "/api/demo", admin, null)).body().get("demoTenant").asBoolean()).isFalse();
		for (String scenario : SCENARIOS) {
			refused(call("POST", "/api/demo/scenarios/" + scenario, admin, null), 403, "NOT_A_DEMO_TENANT");
		}
		assertThat(count("SELECT count(*) FROM receipts WHERE tenant_id = ?", plain.id())).isZero();
		assertThat(count("SELECT count(*) FROM sales_orders WHERE tenant_id = ?", plain.id())).isEqualTo(1);

		Tenant demo = demoTenant(1_000_000_000L);
		for (String email : List.of(demo.accounting(), demo.sales(), demo.warehouse())) {
			refused(call("GET", "/api/demo", login(email), null), 403, "FORBIDDEN");
			for (String scenario : SCENARIOS) {
				refused(call("POST", "/api/demo/scenarios/" + scenario, login(email), null), 403, "FORBIDDEN");
			}
		}
		for (String scenario : SCENARIOS) {
			refused(call("POST", "/api/demo/scenarios/" + scenario, null, null), 401, "UNAUTHENTICATED");
		}
	}
}