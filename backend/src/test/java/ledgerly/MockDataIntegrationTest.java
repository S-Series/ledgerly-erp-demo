package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import ledgerly.mockdata.MockDataGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The generator against a real database, at a small volume and in a tenant of its own: what it
 * loads passes the same reconciliation the hand-made documents pass, the application can go on
 * working with it, and it refuses to run where it should not.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MockDataIntegrationTest extends BillingTestSupport {
	@Autowired MockDataGenerator generator;

	private static final MockDataGenerator.Options SMALL =
			new MockDataGenerator.Options(400, 25, 40, 8, 20260101L, LocalDate.now(ZoneId.of("Asia/Seoul")));

	private <T> T one(String sql, Class<T> type, Object... args) {
		return asOwner(db -> db.queryForObject(sql, type, args));
	}

	private String slug(Tenant tenant) {
		return "t-" + tenant.id().toString().substring(0, 8);
	}

	private Tenant demoTenant() {
		Tenant t = newTenant();
		asOwner(db -> {
			db.update("UPDATE tenants SET demo = true, order_approval_limit = 3000000 WHERE id = ?", t.id());
			db.update("INSERT INTO warehouses (tenant_id, code, name) VALUES (?, 'WH-MAIN', 'Main'), (?, 'WH-EAST', 'East')", t.id(), t.id());
			return null;
		});
		return t;
	}

	@Test
	void generatedDataReconcilesAndTheApplicationCarriesOnWithIt() throws Exception {
		Tenant t = demoTenant();
		MockDataGenerator.Result result = generator.generate(slug(t), SMALL);

		assertThat(result.rows().get("sales_orders")).isEqualTo(400);
		assertThat(result.rows().get("customers")).isEqualTo(25);
		assertThat(result.rows().get("items")).isEqualTo(40);
		assertThat(result.rows().get("journal_entries")).isPositive();
		assertThat(result.orderStatuses()).containsKeys("SHIPPED", "CANCELLED");
		assertThat(result.invoiceStatuses()).containsKeys("PAID");

		// The application's own view of the books, through the API and under row-level security.
		String accounting = login(t.accounting());
		Reply reconciliation = ok(call("GET", "/api/ledger/reconciliation", accounting, null));
		assertThat(reconciliation.body().get("balanced").asBoolean()).isTrue();
		Reply trialBalance = ok(call("GET", "/api/ledger/trial-balance", accounting, null));
		assertThat(trialBalance.body().get("balanced").asBoolean()).isTrue();
		assertThat(one("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND request_id = 'mock-data'",
				Long.class, t.id())).isGreaterThan(400);

		// History is in the past, not stamped with the moment of loading.
		assertThat(one("""
				SELECT count(DISTINCT date_trunc('month', created_at)) FROM sales_orders WHERE tenant_id = ?""", Long.class, t.id()))
				.isGreaterThanOrEqualTo(8);

		// The services carry on from where the generator stopped: the next number follows, and a
		// generated open invoice takes a real deposit.
		Long lastOrder = one("""
				SELECT last_value FROM document_sequences WHERE tenant_id = ? AND doc_type = 'SO' AND year = ?""", Long.class, t.id(),
				SMALL.asOf().getYear());
		World world = newWorld(t);
		Reply invoice = invoice(world, shippedOrder(world, newItem(t, 1_000), 2));
		assertThat(one("""
				SELECT last_value FROM document_sequences WHERE tenant_id = ? AND doc_type = 'SO' AND year = ?""", Long.class, t.id(),
				SMALL.asOf().getYear())).isEqualTo(lastOrder + 1);
		assertThat(invoice.text("invoiceNo")).isNotNull();

		String openInvoice = one("""
				SELECT invoice_no FROM invoices WHERE tenant_id = ? AND request_id = 'mock-data' AND status = 'OPEN'
				ORDER BY invoice_no LIMIT 1""", String.class, t.id());
		Long openAmount = one("SELECT total FROM invoices WHERE tenant_id = ? AND invoice_no = ?", Long.class,
				t.id(), openInvoice);
		bookedDeposit(t, openAmount, openInvoice);
		assertThat(one("SELECT status FROM invoices WHERE tenant_id = ? AND invoice_no = ?", String.class,
				t.id(), openInvoice)).isEqualTo("PAID");
		assertThat(ok(call("GET", "/api/ledger/reconciliation", accounting, null)).body().get("balanced").asBoolean()).isTrue();

		// A second run is refused and changes nothing.
		Long orders = one("SELECT count(*) FROM sales_orders WHERE tenant_id = ?", Long.class, t.id());
		assertThatThrownBy(() -> generator.generate(slug(t), SMALL)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("already holds generated data");
		assertThat(one("SELECT count(*) FROM sales_orders WHERE tenant_id = ?", Long.class, t.id()))
				.isEqualTo(orders);
	}

	@Test
	void aTenantThatIsNotADemoTenantIsRefused() {
		Tenant t = newTenant();
		assertThatThrownBy(() -> generator.generate(slug(t), SMALL)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("not a demo tenant");
		assertThat(one("SELECT count(*) FROM customers WHERE tenant_id = ?", Long.class, t.id())).isZero();
		assertThatThrownBy(() -> generator.generate("no-such-" + UUID.randomUUID().toString().substring(0, 8), SMALL))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void aClosedPeriodInsideTheRangeStopsTheLoadBeforeAnythingIsWritten() {
		Tenant t = demoTenant();
		LocalDate inside = SMALL.asOf().minusMonths(3);
		asOwner(db -> db.update("""
				INSERT INTO fiscal_periods (tenant_id, year, month, status, closed_by, closed_at, reason)
				SELECT ?, ?, ?, 'CLOSED', user_id, now(), 'test' FROM memberships WHERE tenant_id = ? AND role = 'ACCOUNTING'""",
				t.id(), inside.getYear(), inside.getMonthValue(), t.id()));
		assertThatThrownBy(() -> generator.generate(slug(t), SMALL)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("closed period");
		assertThat(one("SELECT count(*) FROM customers WHERE tenant_id = ?", Long.class, t.id())).isZero();
	}
}