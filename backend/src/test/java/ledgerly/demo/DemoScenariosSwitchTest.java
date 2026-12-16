package ledgerly.demo;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ledgerly.platform.ApiException;
import org.junit.jupiter.api.Test;

/** With the switch off, no scenario gets as far as looking at a tenant, a bank or an order. */
class DemoScenariosSwitchTest {
	@Test
	void everyScenarioIsRefusedWhenTheServerHasThemSwitchedOff() {
		DemoScenarios off = new DemoScenarios(null, null, null, null, null, false);
		assertThatThrownBy(off::bankDeposit).isInstanceOfSatisfying(ApiException.class, DemoScenariosSwitchTest::disabled);
		assertThatThrownBy(off::duplicateWebhook).isInstanceOfSatisfying(ApiException.class, DemoScenariosSwitchTest::disabled);
		assertThatThrownBy(() -> off.concurrentApproval(5)).isInstanceOfSatisfying(ApiException.class, DemoScenariosSwitchTest::disabled);
	}

	private static void disabled(ApiException e) {
		org.assertj.core.api.Assertions.assertThat(e.status().value()).isEqualTo(403);
		org.assertj.core.api.Assertions.assertThat(e.code()).isEqualTo("DEMO_SCENARIOS_DISABLED");
	}
}