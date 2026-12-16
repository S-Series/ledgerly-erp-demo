package ledgerly.ledger;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.platform.ApiException;
import ledgerly.platform.Page;
import ledgerly.platform.Sql;
import ledgerly.platform.SystemActor;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reading the ledger, closing a period, and the reconciliation that compares the ledger with the
 * documents it was posted from.
 */
@Service
public class LedgerService {
	public static final String PERIOD_TARGET = "FISCAL_PERIOD";

	public record EntryLine(int lineNo, String accountCode, String accountName, long debit, long credit) {}

	public record Entry(long id, LocalDate entryDate, String description, String sourceType, String sourceId,
			Long reversesEntryId, Long reversedByEntryId, UUID createdBy, String createdByName, Instant createdAt,
			List<EntryLine> lines) {}

	/** Balances are debit minus credit, so a liability or revenue account normally shows a negative figure. */
	public record AccountBalance(String code, String name, String type, String normalSide, long opening, long periodDebit,
			long periodCredit, long closing) {}

	/**
	 * {@code closingDebit} is the sum of the accounts that end with a debit balance and
	 * {@code closingCredit} of those that end with a credit balance; the books balance when they
	 * are equal.
	 */
	public record TrialBalance(Integer year, Integer month, boolean closed, List<AccountBalance> accounts, long periodDebit,
			long periodCredit, long closingDebit, long closingCredit, boolean balanced) {}

	public record Period(int year, int month, String status, UUID closedBy, String closedByName, Instant closedAt, String reason) {}

	/** One comparison between a ledger account and the documents that should explain it. */
	public record Check(String name, String account, long ledger, long documents, long difference) {}

	public record EventProblem(long id, String source, String eventId, String status, int attempts, String lastError,
			boolean conflicting, Instant receivedAt) {}

	public record Reconciliation(List<Check> checks, boolean balanced, List<EventProblem> bankEvents) {}

	private final JdbcTemplate jdbc;
	private final AuditLog auditLog;

	LedgerService(JdbcTemplate jdbc, AuditLog auditLog) {
		this.jdbc = jdbc;
		this.auditLog = auditLog;
	}

	// --- Journal ------------------------------------------------------------------------------

	/** Newest first; the cursor is the id of the last entry of the previous page. */
	@Transactional(readOnly = true)
	public Page<Entry> entries(String sourceType, String sourceId, Long after, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		Map<Long, List<EntryLine>> lines = new HashMap<>();
		List<Entry> rows = jdbc.query("""
				SELECT e.id, e.entry_date, e.description, e.source_type, e.source_id, e.reverses_entry_id,
				       (SELECT r.id FROM journal_entries r WHERE r.tenant_id = e.tenant_id AND r.reverses_entry_id = e.id) AS reversed_by,
				       e.created_by, coalesce(u.display_name, CASE WHEN e.created_by = ? THEN ? END) AS display_name, e.created_at
				FROM journal_entries e LEFT JOIN app_users u ON u.id = e.created_by
				WHERE e.tenant_id = ?
				  AND (?::text IS NULL OR e.source_type = ?)
				  AND (?::text IS NULL OR e.source_id = ?)
				  AND e.id < ?
				ORDER BY e.id DESC LIMIT ?""",
				(rs, i) -> {
					long id = rs.getLong("id");
					return new Entry(id, rs.getObject("entry_date", LocalDate.class), rs.getString("description"),
							rs.getString("source_type"), rs.getString("source_id"), (Long) rs.getObject("reverses_entry_id"),
							(Long) rs.getObject("reversed_by"), rs.getObject("created_by", UUID.class), rs.getString("display_name"),
							rs.getTimestamp("created_at").toInstant(), lines.computeIfAbsent(id, key -> new ArrayList<>()));
				}, SystemActor.ID, SystemActor.NAME, tenantId, sourceType, sourceType, sourceId, sourceId,
				after == null ? Long.MAX_VALUE : after, limit + 1);
		if (!rows.isEmpty()) {
			List<Object> args = new ArrayList<>();
			args.add(tenantId);
			rows.forEach(row -> args.add(row.id()));
			jdbc.query("""
					SELECT l.entry_id, l.line_no, l.account_code, a.name, l.debit, l.credit
					FROM journal_lines l JOIN accounts a ON a.tenant_id = l.tenant_id AND a.code = l.account_code
					WHERE l.tenant_id = ? AND l.entry_id IN (""" + Sql.placeholders(rows.size()) + ") ORDER BY l.entry_id, l.line_no",
					rs -> {
						lines.get(rs.getLong("entry_id")).add(new EntryLine(rs.getInt("line_no"), rs.getString("account_code"),
								rs.getString("name"), rs.getLong("debit"), rs.getLong("credit")));
					}, args.toArray());
		}
		return Page.of(rows, limit, entry -> String.valueOf(entry.id()));
	}

	/**
	 * Every account with what it carried into the month, what moved in it and what it carries out.
	 * Without a month it covers everything posted so far.
	 */
	@Transactional(readOnly = true)
	public TrialBalance trialBalance(Integer year, Integer month) {
		UUID tenantId = TenantContext.required().tenantId();
		LocalDate from = LocalDate.of(1, 1, 1);
		LocalDate to = LocalDate.of(9999, 12, 31);
		boolean closed = false;
		if (year != null && month != null) {
			YearMonth period = yearMonth(year, month);
			from = period.atDay(1);
			to = period.plusMonths(1).atDay(1);
			closed = Boolean.TRUE.equals(jdbc.queryForObject("""
					SELECT EXISTS (SELECT 1 FROM fiscal_periods WHERE tenant_id = ? AND year = ? AND month = ? AND status = 'CLOSED')""",
					Boolean.class, tenantId, year, month));
		}
		List<AccountBalance> accounts = jdbc.query("""
				SELECT a.code, a.name, a.type, a.normal_side,
				       coalesce(sum(x.debit - x.credit) FILTER (WHERE x.entry_date < ?), 0)::bigint AS opening,
				       coalesce(sum(x.debit) FILTER (WHERE x.entry_date >= ?), 0)::bigint AS period_debit,
				       coalesce(sum(x.credit) FILTER (WHERE x.entry_date >= ?), 0)::bigint AS period_credit
				FROM accounts a
				LEFT JOIN (SELECT l.account_code, l.debit, l.credit, e.entry_date
				           FROM journal_lines l JOIN journal_entries e ON e.tenant_id = l.tenant_id AND e.id = l.entry_id
				           WHERE l.tenant_id = ? AND e.entry_date < ?) x ON x.account_code = a.code
				WHERE a.tenant_id = ?
				GROUP BY a.code, a.name, a.type, a.normal_side ORDER BY a.code""",
				(rs, i) -> new AccountBalance(rs.getString("code"), rs.getString("name"), rs.getString("type"),
						rs.getString("normal_side"), rs.getLong("opening"), rs.getLong("period_debit"), rs.getLong("period_credit"),
						rs.getLong("opening") + rs.getLong("period_debit") - rs.getLong("period_credit")),
				from, from, from, tenantId, to, tenantId);
		long periodDebit = accounts.stream().mapToLong(AccountBalance::periodDebit).sum();
		long periodCredit = accounts.stream().mapToLong(AccountBalance::periodCredit).sum();
		long closingDebit = accounts.stream().mapToLong(a -> Math.max(a.closing(), 0)).sum();
		long closingCredit = accounts.stream().mapToLong(a -> Math.max(-a.closing(), 0)).sum();
		return new TrialBalance(year, month, closed, accounts, periodDebit, periodCredit, closingDebit, closingCredit,
				periodDebit == periodCredit && closingDebit == closingCredit);
	}

	// --- Periods ------------------------------------------------------------------------------

	@Transactional(readOnly = true)
	public List<Period> periods() {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("""
				SELECT p.year, p.month, p.status, p.closed_by, u.display_name, p.closed_at, p.reason
				FROM fiscal_periods p LEFT JOIN app_users u ON u.id = p.closed_by
				WHERE p.tenant_id = ? ORDER BY p.year DESC, p.month DESC LIMIT 240""",
				(rs, i) -> new Period(rs.getInt("year"), rs.getInt("month"), rs.getString("status"),
						rs.getObject("closed_by", UUID.class), rs.getString("display_name"),
						rs.getTimestamp("closed_at") == null ? null : rs.getTimestamp("closed_at").toInstant(), rs.getString("reason")),
				tenantId);
	}

	/**
	 * Closes a month for good. The insert waits until every posting into that month that is under
	 * way has finished (see the period lock in the V4 migration), and every posting that starts
	 * afterwards is refused. A month that has not begun cannot be closed; reopening is not built.
	 */
	@Transactional
	public Period close(int year, int month, String reason) {
		TenantContext.Scope scope = TenantContext.required();
		YearMonth period = yearMonth(year, month);
		if (period.isAfter(YearMonth.from(Ledger.today()))) {
			throw new ApiException(HttpStatus.CONFLICT, "PERIOD_IN_FUTURE", "A month that has not begun cannot be closed");
		}
		int inserted = jdbc.update("""
				INSERT INTO fiscal_periods (tenant_id, year, month, status, closed_by, closed_at, reason)
				VALUES (?, ?, ?, 'CLOSED', ?, now(), ?) ON CONFLICT (tenant_id, year, month) DO NOTHING""",
				scope.tenantId(), year, month, scope.userId(), reason);
		if (inserted != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "PERIOD_ALREADY_CLOSED", "This period is already closed");
		}
		auditLog.record("PERIOD_CLOSED", PERIOD_TARGET, period.toString(), Map.of("status", "OPEN"),
				Map.of("status", "CLOSED", "reason", reason));
		return periods().stream().filter(p -> p.year() == year && p.month() == month).findFirst().orElseThrow();
	}

	private static YearMonth yearMonth(int year, int month) {
		if (year < 1900 || year > 9999 || month < 1 || month > 12) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "No such month");
		}
		return YearMonth.of(year, month);
	}

	// --- Reconciliation -----------------------------------------------------------------------

	/**
	 * Compares four ledger accounts with the documents that must explain them to the last unit,
	 * and lists the bank notifications that need a person. A difference here means a bug: there is
	 * no legitimate way for these figures to drift apart.
	 */
	@Transactional(readOnly = true)
	public Reconciliation reconcile() {
		UUID tenantId = TenantContext.required().tenantId();
		Map<String, Object> f = jdbc.queryForMap("""
				SELECT (SELECT coalesce(sum(debit - credit), 0)::bigint FROM journal_lines WHERE tenant_id = ? AND account_code = ?) AS ar,
				       (SELECT coalesce(sum(total - paid_amount - credited_amount), 0)::bigint FROM invoices WHERE tenant_id = ?) AS open_invoices,
				       (SELECT coalesce(sum(credit - debit), 0)::bigint FROM journal_lines WHERE tenant_id = ? AND account_code = ?) AS advances,
				       (SELECT coalesce(sum(amount - applied_amount), 0)::bigint FROM receipts
				        WHERE tenant_id = ? AND reversed_at IS NULL) AS unapplied,
				       (SELECT coalesce(sum(debit - credit), 0)::bigint FROM journal_lines WHERE tenant_id = ? AND account_code = ?) AS cash,
				       (SELECT coalesce(sum(amount), 0)::bigint FROM receipts
				        WHERE tenant_id = ? AND reversed_at IS NULL AND payment_attempt_id IS NULL) AS received,
				       (SELECT coalesce(sum(debit - credit), 0)::bigint FROM journal_lines WHERE tenant_id = ? AND account_code = ?) AS clearing,
				       (SELECT coalesce(sum(amount), 0)::bigint FROM receipts
				        WHERE tenant_id = ? AND reversed_at IS NULL AND payment_attempt_id IS NOT NULL) AS gateway_received,
				       (SELECT coalesce(sum(amount - canceled_amount), 0)::bigint FROM payment_attempts
				        WHERE tenant_id = ? AND status IN ('DONE', 'PARTIAL_CANCELED', 'CANCELED')) AS gateway_held""",
				tenantId, Ledger.RECEIVABLE, tenantId, tenantId, Ledger.ADVANCES, tenantId, tenantId, Ledger.CASH, tenantId,
				tenantId, Ledger.GATEWAY_CLEARING, tenantId, tenantId);
		List<Check> checks = List.of(
				check("Receivables against open invoice balances", Ledger.RECEIVABLE, f.get("ar"), f.get("open_invoices")),
				check("Customer advances against unapplied receipts", Ledger.ADVANCES, f.get("advances"), f.get("unapplied")),
				check("Bank account against bank receipts not reversed", Ledger.CASH, f.get("cash"), f.get("received")),
				check("Gateway clearing against gateway receipts not reversed", Ledger.GATEWAY_CLEARING, f.get("clearing"),
						f.get("gateway_received")),
				check("Gateway receipts against what the payment attempts say the gateway holds", Ledger.GATEWAY_CLEARING,
						f.get("gateway_received"), f.get("gateway_held")));
		List<EventProblem> events = jdbc.query("""
				SELECT id, source, event_id, status, attempts, last_error, conflict_at IS NOT NULL AS conflicting, received_at
				FROM bank_events
				WHERE tenant_id = ?
				  AND (status IN ('FAILED', 'QUARANTINED') OR conflict_at IS NOT NULL
				       OR (status IN ('RECEIVED', 'PROCESSING') AND received_at < now() - interval '5 minutes'))
				ORDER BY id DESC LIMIT 100""",
				(rs, i) -> new EventProblem(rs.getLong("id"), rs.getString("source"), rs.getString("event_id"), rs.getString("status"),
						rs.getInt("attempts"), rs.getString("last_error"), rs.getBoolean("conflicting"),
						rs.getTimestamp("received_at").toInstant()),
				tenantId);
		return new Reconciliation(checks, checks.stream().allMatch(c -> c.difference() == 0), events);
	}

	private static Check check(String name, String account, Object ledger, Object documents) {
		long left = ((Number) ledger).longValue();
		long right = ((Number) documents).longValue();
		return new Check(name, account, left, right, left - right);
	}
}
