package ledgerly.demo;

import ledgerly.identity.Permission;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Administrators only ({@code tenant:manage}); the service refuses tenants that are not demo tenants. */
@RestController
class DemoController {
	private static final String ADMIN = "hasAuthority('" + Permission.TENANT_MANAGE + "')";

	private final DemoScenarios scenarios;

	DemoController(DemoScenarios scenarios) {
		this.scenarios = scenarios;
	}

	@GetMapping("/api/demo")
	@PreAuthorize(ADMIN)
	DemoScenarios.Status status() {
		return scenarios.status();
	}

	@PostMapping("/api/demo/scenarios/bank-deposit")
	@PreAuthorize(ADMIN)
	DemoScenarios.Outcome bankDeposit() {
		return scenarios.bankDeposit();
	}

	@PostMapping("/api/demo/scenarios/duplicate-webhook")
	@PreAuthorize(ADMIN)
	DemoScenarios.Outcome duplicateWebhook() {
		return scenarios.duplicateWebhook();
	}

	@PostMapping("/api/demo/scenarios/concurrent-approval")
	@PreAuthorize(ADMIN)
	DemoScenarios.Outcome concurrentApproval(@RequestParam(defaultValue = "5") int attempts) {
		return scenarios.concurrentApproval(attempts);
	}
}