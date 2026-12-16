package ledgerly.ledger;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import ledgerly.platform.ApiException;
import ledgerly.platform.DocumentNumbers;
import ledgerly.platform.RequestIdFilter;
import ledgerly.platform.TenantContext;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes journal entries. Every posting joins the transaction of the document that causes it, so
 * a document and its entry exist together or not at all.
 *
 * <p>The ledger is append-only: an entry is never changed, it is taken back by a second entry
 * with the sides swapped. Two rules are checked here for a clear error message and enforced again
 * by the database, which has the last word: an entry balances, and nothing is posted into a closed
 * period.
 */
@Component
public class Ledger {
	public static final String CASH = "1100";
	/** Card payments the gateway has confirmed and not yet paid out. */
	public static final String GATEWAY_CLEARING = "1150";
	public static final String RECEIVABLE = "1200";
	public static final String VAT_PAYABLE = "2100";
	public static final String ADVANCES = "2200";
	public static final String REVENUE = "4100";
	public static final String SALES_RETURNS = "4190";

	/** SQLSTATE raised by the database when an entry is dated in a closed period. */
	public static final String PERIOD_CLOSED_STATE = "LG001";

	public record Line(String account, long debit, long credit) {
		public static Line debit(String account, long amount) {
			return new Line(account, amount, 0);
		}

		public static Line credit(String account, long amount) {
			return new Line(account, 0, amount);
		}
	}

	private final JdbcTemplate jdbc;

	Ledger(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** Today in the tenants' business zone: the date of every document that is not backdated. */
	public static LocalDate today() {
		return LocalDate.now(DocumentNumbers.BUSINESS_ZONE);
	}

	public static ApiException periodClosed(LocalDate date) {
		return new ApiException(HttpStatus.CONFLICT, "PERIOD_CLOSED",
				"The period " + date.getYear() + "-" + String.format("%02d", date.getMonthValue()) + " is closed");
	}

	public boolean isClosed(LocalDate date) {
		UUID tenantId = TenantContext.required().tenantId();
		return Boolean.TRUE.equals(jdbc.queryForObject("""
				SELECT EXISTS (SELECT 1 FROM fiscal_periods
				               WHERE tenant_id = ? AND year = ? AND month = ? AND status = 'CLOSED')""",
				Boolean.class, tenantId, date.getYear(), date.getMonthValue()));
	}

	/** Called before a document takes its locks, so a closed period is reported before any work is done. */
	public void requireOpen(LocalDate date) {
		if (isClosed(date)) {
			throw periodClosed(date);
		}
	}

	/**
	 * Posts one entry and returns its id. Lines with a zero amount are left out (an invoice without
	 * tax has no tax line). Entry and lines go to the database as one statement.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public long post(LocalDate date, String description, String sourceType, String sourceId, List<Line> lines) {
		TenantContext.Scope scope = TenantContext.required();
		List<Line> kept = lines.stream().filter(line -> line.debit() != 0 || line.credit() != 0).toList();
		long debit = kept.stream().mapToLong(Line::debit).sum();
		long credit = kept.stream().mapToLong(Line::credit).sum();
		if (kept.size() < 2 || debit != credit) {
			throw new IllegalStateException("Unbalanced entry for " + sourceType + " " + sourceId + ": " + debit + " / " + credit);
		}
		StringBuilder values = new StringBuilder();
		List<Object> args = new ArrayList<>(List.of(scope.tenantId(), date, description, sourceType, sourceId, scope.userId()));
		args.add(RequestIdFilter.current());
		args.add(scope.tenantId());
		for (int i = 0; i < kept.size(); i++) {
			values.append(i == 0 ? "" : ", ").append("(?::int, ?::text, ?::bigint, ?::bigint)");
			args.addAll(List.of(i + 1, kept.get(i).account(), kept.get(i).debit(), kept.get(i).credit()));
		}
		try {
			return jdbc.query("WITH e AS (INSERT INTO journal_entries"
					+ " (tenant_id, entry_date, description, source_type, source_id, created_by, request_id)"
					+ " VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id)"
					+ " INSERT INTO journal_lines (tenant_id, entry_id, line_no, account_code, debit, credit)"
					+ " SELECT ?, e.id, v.line_no, v.account_code, v.debit, v.credit FROM e, (VALUES " + values
					+ ") AS v(line_no, account_code, debit, credit) RETURNING entry_id",
					(rs, i) -> rs.getLong(1), args.toArray()).get(0);
		} catch (DataAccessException e) {
			throw translate(e, date);
		}
	}

	/**
	 * Takes back everything posted for one source document: each of its entries that is not yet
	 * reversed gets a mirror entry dated {@code date}. Returns how many entries were mirrored.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int reverseAll(String sourceType, String sourceId, LocalDate date, String description) {
		TenantContext.Scope scope = TenantContext.required();
		try {
			return jdbc.query("""
					WITH e AS (
					    INSERT INTO journal_entries (tenant_id, entry_date, description, source_type, source_id,
					        reverses_entry_id, created_by, request_id)
					    SELECT o.tenant_id, ?, ?, o.source_type, o.source_id, o.id, ?, ?
					    FROM journal_entries o
					    WHERE o.tenant_id = ? AND o.source_type = ? AND o.source_id = ? AND o.reverses_entry_id IS NULL
					      AND NOT EXISTS (SELECT 1 FROM journal_entries r
					                      WHERE r.tenant_id = o.tenant_id AND r.reverses_entry_id = o.id)
					    ORDER BY o.id
					    RETURNING id, reverses_entry_id)
					INSERT INTO journal_lines (tenant_id, entry_id, line_no, account_code, debit, credit)
					SELECT l.tenant_id, e.id, l.line_no, l.account_code, l.credit, l.debit
					FROM e JOIN journal_lines l ON l.tenant_id = ? AND l.entry_id = e.reverses_entry_id
					RETURNING entry_id""",
					(rs, i) -> rs.getLong(1), date, description, scope.userId(), RequestIdFilter.current(), scope.tenantId(),
					sourceType, sourceId, scope.tenantId()).stream().distinct().toList().size();
		} catch (DataAccessException e) {
			throw translate(e, date);
		}
	}

	/** True when the database refused something because of a closed period, however deep the cause sits. */
	public static boolean isPeriodClosed(Throwable e) {
		for (Throwable cause = e; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
			if (cause instanceof SQLException sql && PERIOD_CLOSED_STATE.equals(sql.getSQLState())) {
				return true;
			}
		}
		return false;
	}

	private static RuntimeException translate(DataAccessException e, LocalDate date) {
		return isPeriodClosed(e) ? periodClosed(date) : e;
	}
}
