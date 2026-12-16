package ledgerly.platform;

import java.time.Clock;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Gap-free document numbers such as {@code MOA-SO-2026-000001}: one counter per tenant, document
 * type and year.
 *
 * <p>The number is taken inside the document's own transaction. The counter row stays locked until
 * that transaction ends, so the next document waits, and a rollback returns the number. That is
 * what makes the series gap-free, and it is also the price: documents of one type are numbered one
 * at a time per tenant. A database sequence would not wait, but it would leave gaps.
 */
@Component
public class DocumentNumbers {
	/** The year in a number is the business year; the demo's tenants all work in this zone. */
	public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

	private final JdbcTemplate jdbc;
	private final Clock clock;

	DocumentNumbers(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
		this.clock = Clock.system(BUSINESS_ZONE);
	}

	/** {@code docType} is the short code inside the number: SO, SH or RT. */
	@Transactional(propagation = Propagation.MANDATORY)
	public String next(String docType) {
		UUID tenantId = TenantContext.required().tenantId();
		int year = clock.instant().atZone(BUSINESS_ZONE).getYear();
		return jdbc.queryForObject("""
				INSERT INTO document_sequences (tenant_id, doc_type, year, last_value) VALUES (?, ?, ?, 1)
				ON CONFLICT (tenant_id, doc_type, year) DO UPDATE SET last_value = document_sequences.last_value + 1
				RETURNING last_value, (SELECT document_prefix FROM tenants WHERE id = document_sequences.tenant_id)""",
				(rs, i) -> {
					String prefix = rs.getString(2);
					return (prefix == null || prefix.isEmpty() ? "" : prefix + "-")
							+ docType + "-" + year + "-" + String.format("%06d", rs.getLong(1));
				}, tenantId, docType, year);
	}
}
