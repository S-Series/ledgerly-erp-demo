package ledgerly.ledger;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import ledgerly.identity.Permission;
import ledgerly.platform.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The books are read with {@code ledger:read} and a period is closed with {@code ledger:close}. */
@RestController
class LedgerController {
	private static final String READ = "hasAuthority('" + Permission.LEDGER_READ + "')";
	private static final String CLOSE = "hasAuthority('" + Permission.LEDGER_CLOSE + "')";

	record CloseRequest(@NotBlank @Size(max = 200) String reason) {}

	private final LedgerService ledger;

	LedgerController(LedgerService ledger) {
		this.ledger = ledger;
	}

	@GetMapping("/api/ledger/entries")
	@PreAuthorize(READ)
	Page<LedgerService.Entry> entries(@RequestParam(required = false) String sourceType,
			@RequestParam(required = false) String sourceId, @RequestParam(required = false) Long after,
			@RequestParam(defaultValue = "50") int limit) {
		return ledger.entries(blankToNull(sourceType), blankToNull(sourceId), after, Page.clamp(limit));
	}

	@GetMapping("/api/ledger/trial-balance")
	@PreAuthorize(READ)
	LedgerService.TrialBalance trialBalance(@RequestParam(required = false) Integer year,
			@RequestParam(required = false) Integer month) {
		return ledger.trialBalance(year, month);
	}

	@GetMapping("/api/ledger/reconciliation")
	@PreAuthorize(READ)
	LedgerService.Reconciliation reconciliation() {
		return ledger.reconcile();
	}

	@GetMapping("/api/ledger/periods")
	@PreAuthorize(READ)
	List<LedgerService.Period> periods() {
		return ledger.periods();
	}

	@PostMapping("/api/ledger/periods/{year}/{month}/close")
	@PreAuthorize(CLOSE)
	LedgerService.Period close(@PathVariable int year, @PathVariable int month, @Valid @RequestBody CloseRequest body) {
		return ledger.close(year, month, body.reason().strip());
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}
}
