package ledgerly.bank;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import ledgerly.identity.Permission;
import ledgerly.ledger.Ledger;
import ledgerly.platform.ApiException;
import ledgerly.platform.Page;
import ledgerly.platform.TenantContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The tenant's view of its bank notifications, and the controls of the mock bank.
 *
 * <p>The mock bank endpoints exist in every build but answer 404 unless the mock is switched on;
 * the screen asks {@code GET /api/mock-bank} first and shows its panel only then.
 */
@RestController
class BankController {
	record Event(long id, String source, String eventId, String status, int attempts, String lastError, boolean conflicting,
			String accountNo, String payload, Instant receivedAt, Instant processedAt, UUID receiptId, String receiptNo) {}

	record Account(String accountNo, String bankName) {}

	record MockStatus(boolean enabled, List<Account> accounts) {}

	record DepositRequest(@NotNull @Pattern(regexp = "[0-9-]{6,30}") String accountNo,
			@NotNull @Min(1) @Max(1_000_000_000_000L) Long amount, @Size(max = 200) String memo, @Size(max = 100) String payerName,
			LocalDate valueDate, MockBank.Mode mode, @Min(1) @Max(120) Integer delaySeconds) {}

	private final JdbcTemplate jdbc;
	private final BankSettings settings;
	private final ObjectProvider<MockBank> mockBank;

	BankController(JdbcTemplate jdbc, BankSettings settings, ObjectProvider<MockBank> mockBank) {
		this.jdbc = jdbc;
		this.settings = settings;
		this.mockBank = mockBank;
	}

	/** Newest first; the cursor is the id of the last event of the previous page. */
	@GetMapping("/api/bank/events")
	@PreAuthorize("hasAuthority('" + Permission.LEDGER_READ + "')")
	@Transactional(readOnly = true)
	public Page<Event> events(@RequestParam(required = false) String status, @RequestParam(required = false) Long after,
			@RequestParam(defaultValue = "50") int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		int size = Page.clamp(limit);
		String wanted = status == null || status.isBlank() ? null : status.strip();
		List<Event> rows = jdbc.query("""
				SELECT e.id, e.source, e.event_id, e.status, e.attempts, e.last_error, e.conflict_at IS NOT NULL AS conflicting,
				       e.account_no, e.payload, e.received_at, e.processed_at, r.id AS receipt_id, r.receipt_no
				FROM bank_events e LEFT JOIN receipts r ON r.tenant_id = e.tenant_id AND r.bank_event_id = e.id
				WHERE e.tenant_id = ? AND (?::text IS NULL OR e.status = ?) AND e.id < ?
				ORDER BY e.id DESC LIMIT ?""",
				(rs, i) -> new Event(rs.getLong("id"), rs.getString("source"), rs.getString("event_id"), rs.getString("status"),
						rs.getInt("attempts"), rs.getString("last_error"), rs.getBoolean("conflicting"), rs.getString("account_no"),
						rs.getString("payload"), rs.getTimestamp("received_at").toInstant(),
						rs.getTimestamp("processed_at") == null ? null : rs.getTimestamp("processed_at").toInstant(),
						rs.getObject("receipt_id", UUID.class), rs.getString("receipt_no")),
				tenantId, wanted, wanted, after == null ? Long.MAX_VALUE : after, size + 1);
		return Page.of(rows, size, event -> String.valueOf(event.id()));
	}

	@GetMapping("/api/mock-bank")
	@Transactional(readOnly = true)
	public MockStatus mockStatus() {
		if (!settings.mockEnabled()) {
			return new MockStatus(false, List.of());
		}
		UUID tenantId = TenantContext.required().tenantId();
		return new MockStatus(true, jdbc.query("SELECT account_no, bank_name FROM bank_accounts WHERE tenant_id = ? ORDER BY account_no",
				(rs, i) -> new Account(rs.getString(1), rs.getString(2)), tenantId));
	}

	/**
	 * Tells the mock bank to report a deposit. The account may be the tenant's own or one that
	 * nobody owns (to see what happens to such a notification), but not another tenant's: the mock
	 * is driven from inside the application, and a member of one tenant has no business creating
	 * documents in another.
	 */
	@PostMapping("/api/mock-bank/deposits")
	@PreAuthorize("hasAuthority('" + Permission.PAYMENTS_MATCH + "')")
	MockBank.Sent deposit(@Valid @RequestBody DepositRequest body) {
		MockBank bank = mockBank.getIfAvailable();
		if (bank == null) {
			throw new ApiException(HttpStatus.NOT_FOUND, "MOCK_BANK_DISABLED", "The mock bank is not enabled");
		}
		UUID tenantId = TenantContext.required().tenantId();
		List<UUID> owner = jdbc.queryForList("SELECT tenant_id FROM bank_account_owner(?)", UUID.class, body.accountNo());
		if (!owner.isEmpty() && !owner.get(0).equals(tenantId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "That account belongs to another company");
		}
		MockBank.Mode mode = body.mode() == null ? MockBank.Mode.NORMAL : body.mode();
		return bank.send(new MockBank.Instruction(body.accountNo(), body.amount(), blankToNull(body.memo()),
				blankToNull(body.payerName()), body.valueDate() == null ? Ledger.today() : body.valueDate(), mode,
				body.delaySeconds() == null ? 10 : body.delaySeconds()));
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}
}
