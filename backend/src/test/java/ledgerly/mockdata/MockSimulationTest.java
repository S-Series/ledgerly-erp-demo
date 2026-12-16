package ledgerly.mockdata;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The simulation alone, without a database: what it produces is fixed by the seed and adds up. */
class MockSimulationTest {
	private static final UUID TENANT = UUID.fromString("33333333-3333-4333-8333-333333333333");

	private static MockSimulation run(long seed, int orders) {
		MockSimulation.Context context = new MockSimulation.Context(TENANT, "SIM", 1000, 3_000_000, "KRW", id(1), id(2), id(3), id(4),
				List.of(id(5), id(6)), List.of("WH-A", "WH-B"), id(7), "999-000-111", Map.of("SO:2026", 12L));
		MockSimulation sim = new MockSimulation(context, new MockDataGenerator.Options(orders, orders / 40, orders / 30, 12, seed, LocalDate.of(2026, 12, 16)));
		sim.run();
		return sim;
	}

	private static UUID id(int n) {
		return UUID.fromString("00000000-0000-4000-8000-0000000000" + String.format("%02d", n + 10));
	}

	@Test
	void theSameSeedGivesTheSameDataAndAnotherSeedDoesNot() {
		MockSimulation first = run(42, 800);
		MockSimulation second = run(42, 800);
		assertThat(second.movements.text.toString()).isEqualTo(first.movements.text.toString());
		assertThat(second.applications.text.toString()).isEqualTo(first.applications.text.toString());
		assertThat(second.creditNotes.text.toString()).isEqualTo(first.creditNotes.text.toString());
		assertThat(second.audits.toString()).isEqualTo(first.audits.toString());
		assertThat(second.sequences).isEqualTo(first.sequences);
		assertThat(run(43, 800).movements.text.toString()).isNotEqualTo(first.movements.text.toString());
	}

	@Test
	void theSimulatedBooksAddUp() {
		MockSimulation sim = run(7, 6000);
		Map<String, Long> balance = new HashMap<>();
		for (MockSimulation.Entry entry : sim.entries) {
			long debit = entry.lines.stream().mapToLong(MockSimulation.EntryLine::debit).sum();
			long credit = entry.lines.stream().mapToLong(MockSimulation.EntryLine::credit).sum();
			assertThat(debit).as(entry.description).isEqualTo(credit).isPositive();
			entry.lines.forEach(line -> balance.merge(line.account(), line.debit() - line.credit(), Long::sum));
		}
		long open = sim.invoices.stream().mapToLong(MockSimulation.Invoice::open).sum();
		long standing = sim.receipts.stream().filter(r -> r.reversedAt == null).mapToLong(r -> r.amount).sum();
		long unapplied = sim.receipts.stream().filter(r -> r.reversedAt == null).mapToLong(r -> r.amount - r.applied).sum();
		assertThat(balance.get("1200")).isEqualTo(open);
		assertThat(balance.get("1100")).isEqualTo(standing);
		assertThat(-balance.getOrDefault("2200", 0L)).isEqualTo(unapplied);
		assertThat(sim.invoices).allSatisfy(invoice -> {
			assertThat(invoice.paid).isEqualTo(invoice.applied.values().stream().mapToLong(Long::longValue).sum());
			assertThat(invoice.paid + invoice.credited).isBetween(0L, invoice.total);
		});
		// The tax of a fully invoiced order is shared out to the last unit.
		assertThat(sim.orders).filteredOn(order -> order.status.equals("SHIPPED") && order.invoices.size() > 1
				&& order.lines.stream().allMatch(line -> line.invoiced == line.quantity && line.returned == 0)
				&& order.invoices.stream().allMatch(invoice -> invoice.voidSubtotal == 0))
				.allSatisfy(order -> assertThat(order.invoices.stream().mapToLong(invoice -> invoice.tax).sum()).isEqualTo(order.tax));
		// Numbering continues from what the tenant already had and has no gaps.
		assertThat(sim.sequences.get("SO:2026")).isEqualTo(12L + sim.orders.stream().filter(order -> order.orderNo.contains("-2026-")).count());
		assertThat(sim.orders).extracting(order -> order.orderNo).doesNotHaveDuplicates().allMatch(no -> no.startsWith("SIM-SO-20"));
		// Every state the brief asks for shows up at this size.
		assertThat(sim.orders).extracting(order -> order.status)
				.contains("DRAFT", "PENDING_APPROVAL", "CONFIRMED", "PARTIALLY_SHIPPED", "SHIPPED", "CLOSED", "CANCELLED");
		assertThat(sim.invoices).extracting(MockSimulation.Invoice::status).contains("OPEN", "PARTIALLY_PAID", "PAID", "VOID");
		assertThat(sim.returns.rows).isPositive();
		assertThat(sim.receipts).anyMatch(receipt -> receipt.reversedAt != null);
	}
}