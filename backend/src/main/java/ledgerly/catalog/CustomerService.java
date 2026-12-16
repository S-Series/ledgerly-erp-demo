package ledgerly.catalog;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.platform.ApiException;
import ledgerly.platform.Page;
import ledgerly.platform.TenantContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerService {
	public record Customer(UUID id, String code, String name, long creditLimit, String status, int version,
			Instant createdAt, Instant updatedAt) {}

	public record NewCustomer(String code, String name, long creditLimit) {}

	public record CustomerChange(String name, long creditLimit, String status, int version) {}

	private static final String COLUMNS = "id, code, name, credit_limit, status, version, created_at, updated_at";
	private static final RowMapper<Customer> MAPPER = (rs, i) -> new Customer(rs.getObject("id", UUID.class),
			rs.getString("code"), rs.getString("name"), rs.getLong("credit_limit"), rs.getString("status"),
			rs.getInt("version"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;
	private final AuditLog auditLog;

	CustomerService(JdbcTemplate jdbc, AuditLog auditLog) {
		this.jdbc = jdbc;
		this.auditLog = auditLog;
	}

	/** Ordered by code; {@code afterCode} is the last code of the previous page. */
	@Transactional(readOnly = true)
	public Page<Customer> list(String search, String afterCode, int limit) {
		UUID tenantId = TenantContext.required().tenantId();
		String term = search == null ? "" : search.strip();
		String pattern = Page.contains(term);
		List<Customer> rows = jdbc.query("SELECT " + COLUMNS + """
				 FROM customers
				WHERE tenant_id = ? AND code > ? AND (? = '' OR code ILIKE ? ESCAPE '\\' OR name ILIKE ? ESCAPE '\\')
				ORDER BY code LIMIT ?""",
				MAPPER, tenantId, afterCode == null ? "" : afterCode, term, pattern, pattern, limit + 1);
		return Page.of(rows, limit, Customer::code);
	}

	@Transactional(readOnly = true)
	public Customer get(UUID id) {
		UUID tenantId = TenantContext.required().tenantId();
		return jdbc.query("SELECT " + COLUMNS + " FROM customers WHERE tenant_id = ? AND id = ?", MAPPER, tenantId, id)
				.stream().findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "No such customer in this tenant"));
	}

	@Transactional
	public Customer create(NewCustomer customer) {
		UUID tenantId = TenantContext.required().tenantId();
		UUID id;
		try {
			id = jdbc.queryForObject("INSERT INTO customers (tenant_id, code, name, credit_limit) VALUES (?, ?, ?, ?) RETURNING id",
					UUID.class, tenantId, customer.code(), customer.name(), customer.creditLimit());
		} catch (DuplicateKeyException e) {
			throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_CODE", "A customer with this code already exists");
		}
		Customer created = get(id);
		auditLog.record("CUSTOMER_CREATED", "CUSTOMER", id.toString(), null, state(created));
		return created;
	}

	/** Optimistic update: zero rows match if someone else saved since the caller read {@code version}. */
	@Transactional
	public Customer update(UUID id, CustomerChange change) {
		Customer before = get(id);
		int updated = jdbc.update("""
				UPDATE customers SET name = ?, credit_limit = ?, status = ?, version = version + 1, updated_at = now()
				WHERE tenant_id = ? AND id = ? AND version = ?""",
				change.name(), change.creditLimit(), change.status(), TenantContext.required().tenantId(), id, change.version());
		if (updated != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_VERSION", "The customer was changed by someone else; reload and retry");
		}
		Customer after = get(id);
		auditLog.record("CUSTOMER_UPDATED", "CUSTOMER", id.toString(), state(before), state(after));
		return after;
	}

	private static Map<String, Object> state(Customer c) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("code", c.code());
		map.put("name", c.name());
		map.put("creditLimit", c.creditLimit());
		map.put("status", c.status());
		return map;
	}
}
