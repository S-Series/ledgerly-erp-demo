package ledgerly.mockdata;

import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import ledgerly.mockdata.MockSimulation.Audit;
import ledgerly.mockdata.MockSimulation.Context;
import ledgerly.mockdata.MockSimulation.Entry;
import ledgerly.mockdata.MockSimulation.Tab;
import ledgerly.platform.SystemActor;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads eighteen months of made-up business into a demo tenant.
 *
 * <p><b>This does not go through the domain services.</b> {@link MockSimulation} plays the
 * business out in memory and this class writes the resulting rows with COPY, connected as the
 * migration role (which is not subject to row-level security or the application's grants). The
 * services could not do it: they stamp every row with the current time, and at about seven
 * seconds an order against a remote database twenty thousand orders would take two days.
 *
 * <p>What keeps the data honest instead: everything is loaded in one transaction, the database's
 * own constraints and triggers apply to every row (the per-entry balance trigger included), and
 * before the commit the ledgers are checked against the documents with the same questions the
 * integration tests ask. If any answer is not zero the transaction is rolled back.
 *
 * <p>It refuses a tenant that is not marked as a demo tenant, and a tenant that already holds
 * generated data. It closes no fiscal period.
 */
@Service
public class MockDataGenerator {
	private static final Logger log = LoggerFactory.getLogger(MockDataGenerator.class);

	public record Options(int orders, int customers, int items, int months, long seed, LocalDate asOf) {
		public Options {
			if (orders < 1 || customers < 1 || items < 1 || months < 1 || months > 60) {
				throw new IllegalArgumentException("orders, customers, items must be positive and months between 1 and 60");
			}
		}
	}

	public record Result(String tenant, Map<String, Integer> rows, Map<String, Long> orderStatuses, Map<String, Long> invoiceStatuses,
			long simulateMs, long loadMs, long verifyMs, long commitMs) {}

	/** What must be zero for a tenant before its generated data may be committed. {@code ?} is the tenant id. */
	static final Map<String, String> CHECKS = checks();

	private final String url;
	private final String user;
	private final String password;
	private final JsonMapper json;

	MockDataGenerator(@Value("${spring.flyway.url}") String url, @Value("${spring.flyway.user}") String user,
			@Value("${spring.flyway.password}") String password, JsonMapper json) {
		this.url = url;
		this.user = user;
		this.password = password;
		this.json = json;
	}

	public Result generate(String tenantSlug, Options options) throws SQLException {
		try (Connection db = DriverManager.getConnection(url, user, password)) {
			db.setAutoCommit(false);
			try {
				Result result = load(db, tenantSlug, options);
				return result;
			} catch (SQLException | RuntimeException e) {
				db.rollback();
				throw e;
			}
		}
	}

	private Result load(Connection db, String tenantSlug, Options options) throws SQLException {
		Context context = context(db, tenantSlug, options);
		long started = System.currentTimeMillis();
		MockSimulation sim = new MockSimulation(context, options);
		sim.run();
		long simulated = System.currentTimeMillis();
		log.info("Simulated {} orders for {} in {} ms", sim.orders.size(), tenantSlug, simulated - started);

		UUID tenantId = context.tenantId();
		Map<String, Integer> rows = new LinkedHashMap<>();

		Tab customers = new Tab();
		for (MockSimulation.Customer c : sim.customers) {
			customers.row(c.id, tenantId, c.code, c.name, c.creditLimit, c.terms);
		}
		copy(db, rows, "customers", "id, tenant_id, code, name, credit_limit, payment_terms_days", customers);

		Tab items = new Tab();
		for (MockSimulation.Item i : sim.items) {
			items.row(i.id, tenantId, i.sku, i.name, i.unit, i.price, i.cost);
		}
		copy(db, rows, "items", "id, tenant_id, sku, name, unit, unit_price, standard_cost", items);

		Tab balances = new Tab();
		sim.stock.forEach((key, balance) -> {
			String[] parts = key.split(":");
			balances.row(tenantId, parts[0], context.warehouseIds().get(Integer.parseInt(parts[1])), balance.onHand, balance.reserved,
					balance.updatedAt);
		});
		copy(db, rows, "stock_balances", "tenant_id, item_id, warehouse_id, on_hand, reserved, updated_at", balances);
		copy(db, rows, "stock_movements", "tenant_id, item_id, warehouse_id, type, quantity, on_hand_after, reserved_after, reason,"
				+ " reference_type, reference_id, idempotency_key, request_hash, actor_user_id, request_id, created_at", sim.movements);

		Tab orders = new Tab();
		Tab orderLines = new Tab();
		for (MockSimulation.Order o : sim.orders) {
			orders.row(o.id, tenantId, o.orderNo, o.customer.id, context.warehouseIds().get(o.warehouse), o.status, context.currency(),
					context.taxRateBps(), o.subtotal, o.tax, o.total, o.note, o.reasonsSet ? String.join(",", o.reasons) : null, context.sales(),
					o.submittedAt == null ? null : context.sales(), o.submittedAt, o.approvedBy, o.approvedAt, o.rejectionReason, o.closeReason,
					o.closedAt, o.version, o.createdAt, o.updatedAt);
			for (MockSimulation.Line l : o.lines) {
				orderLines.row(l.id, tenantId, o.id, l.lineNo, l.item.id, l.item.sku, l.item.name, l.item.unit, l.item.price, l.quantity,
						l.item.price * l.quantity, l.reserved, l.shipped, l.returned, l.invoiced, l.credited);
			}
		}
		copy(db, rows, "sales_orders", "id, tenant_id, order_no, customer_id, warehouse_id, status, currency, tax_rate_bps, subtotal, tax,"
				+ " total, note, approval_reasons, created_by, submitted_by, submitted_at, approved_by, approved_at, rejection_reason,"
				+ " close_reason, closed_at, version, created_at, updated_at", orders);
		copy(db, rows, "sales_order_lines", "id, tenant_id, order_id, line_no, item_id, sku, item_name, unit, unit_price, quantity,"
				+ " line_total, reserved_qty, shipped_qty, returned_qty, invoiced_qty, credited_qty", orderLines);
		copy(db, rows, "shipments", "id, tenant_id, shipment_no, order_id, idempotency_key, request_hash, created_by, request_id, created_at",
				sim.shipments);
		copy(db, rows, "shipment_lines", "id, tenant_id, shipment_id, order_id, order_line_id, quantity", sim.shipmentLines);
		copy(db, rows, "sales_returns", "id, tenant_id, return_no, order_id, shipment_id, reason, idempotency_key, request_hash, created_by,"
				+ " request_id, created_at", sim.returns);
		copy(db, rows, "sales_return_lines", "tenant_id, return_id, shipment_id, shipment_line_id, quantity", sim.returnLines);

		Tab invoices = new Tab();
		Tab invoiceLines = new Tab();
		for (MockSimulation.Invoice i : sim.invoices) {
			invoices.row(i.id, tenantId, i.invoiceNo, i.order.id, i.order.customer.id, i.date, i.due, context.currency(), i.subtotal, i.tax,
					i.total, i.paid, i.credited, i.status(), i.key, i.hash, context.accounting(), MockSimulation.REQUEST_ID, i.createdAt);
			for (MockSimulation.InvoiceLine l : i.lines) {
				invoiceLines.row(l.id, tenantId, i.id, i.order.id, l.line.id, l.quantity, l.line.item.price, l.line.item.price * l.quantity,
						l.credited);
			}
		}
		copy(db, rows, "invoices", "id, tenant_id, invoice_no, order_id, customer_id, invoice_date, due_date, currency, subtotal, tax, total,"
				+ " paid_amount, credited_amount, status, idempotency_key, request_hash, created_by, request_id, created_at", invoices);
		copy(db, rows, "invoice_lines", "id, tenant_id, invoice_id, order_id, order_line_id, quantity, unit_price, line_total, credited_qty",
				invoiceLines);
		copy(db, rows, "credit_notes", "id, tenant_id, credit_no, invoice_id, kind, sales_return_id, reason, credit_date, subtotal, tax, total,"
				+ " created_by, request_id, created_at", sim.creditNotes);
		copy(db, rows, "credit_note_lines", "tenant_id, credit_note_id, invoice_id, invoice_line_id, quantity, amount", sim.creditNoteLines);

		// Receipts point at bank events and journal lines at entries, both by an identity value,
		// so those are taken from the sequences first and written explicitly.
		long[] eventIds = reserve(db, "bank_events", sim.bankEvents.size());
		Tab events = new Tab();
		for (int i = 0; i < sim.bankEvents.size(); i++) {
			MockSimulation.BankEvent e = sim.bankEvents.get(i);
			events.row(eventIds[i], MockSimulation.BANK_SOURCE, e.eventId(), e.payload(), MockSimulation.sha256(e.payload()), true,
					context.bankAccountNo(), tenantId, "PROCESSED", 1, e.at(), e.at(), e.at());
		}
		copy(db, rows, "bank_events", "id, source, event_id, payload, payload_hash, signature_valid, account_no, tenant_id, status, attempts,"
				+ " next_attempt_at, received_at, processed_at", events);

		Tab receipts = new Tab();
		for (MockSimulation.Receipt r : sim.receipts) {
			receipts.row(r.id, tenantId, r.receiptNo, eventIds[r.bankEvent], context.bankAccountId(), r.customer == null ? null : r.customer.id,
					r.date, r.date, r.amount, r.applied, r.status(), r.payer, r.memo, r.reversedAt == null ? null : context.accounting(),
					r.reversedAt, r.reversalReason, r.version, SystemActor.ID, MockSimulation.REQUEST_ID, r.createdAt);
		}
		copy(db, rows, "receipts", "id, tenant_id, receipt_no, bank_event_id, bank_account_id, customer_id, receipt_date, value_date, amount,"
				+ " applied_amount, status, payer_name, memo, reversed_by, reversed_at, reversal_reason, version, created_by, request_id,"
				+ " created_at", receipts);
		copy(db, rows, "receipt_applications", "tenant_id, receipt_id, invoice_id, amount, reason, idempotency_key, request_hash, created_by,"
				+ " request_id, created_at", sim.applications);

		long[] entryIds = reserve(db, "journal_entries", sim.entries.size());
		Tab entries = new Tab();
		Tab lines = new Tab();
		for (Entry e : sim.entries) {
			entries.row(entryIds[e.index], tenantId, e.date, e.description, e.sourceType, e.sourceId,
					e.reverses == null ? null : entryIds[e.reverses.index], e.createdBy, MockSimulation.REQUEST_ID, e.createdAt);
			for (int i = 0; i < e.lines.size(); i++) {
				lines.row(tenantId, entryIds[e.index], i + 1, e.lines.get(i).account(), e.lines.get(i).debit(), e.lines.get(i).credit());
			}
		}
		copy(db, rows, "journal_entries", "id, tenant_id, entry_date, description, source_type, source_id, reverses_entry_id, created_by,"
				+ " request_id, created_at", entries);
		copy(db, rows, "journal_lines", "tenant_id, entry_id, line_no, account_code, debit, credit", lines);

		Tab audits = new Tab();
		for (Audit a : sim.audits) {
			Map<String, Object> after = a.after();
			if (a.bankEvent() != null) {
				after = new LinkedHashMap<>(after);
				after.put("bankEventId", eventIds[a.bankEvent()]);
			}
			audits.row(tenantId, a.actor(), a.action(), a.targetType(), a.targetId(), a.before() == null ? null : json.writeValueAsString(a.before()),
					after == null ? null : json.writeValueAsString(after), MockSimulation.REQUEST_ID, a.at());
		}
		copy(db, rows, "audit_log", "tenant_id, actor_user_id, action, target_type, target_id, before_state, after_state, request_id, created_at",
				audits);

		try (PreparedStatement upsert = db.prepareStatement("""
				INSERT INTO document_sequences (tenant_id, doc_type, year, last_value) VALUES (?, ?, ?, ?)
				ON CONFLICT (tenant_id, doc_type, year) DO UPDATE SET last_value = excluded.last_value""")) {
			for (Map.Entry<String, Long> sequence : sim.sequences.entrySet()) {
				String[] parts = sequence.getKey().split(":");
				upsert.setObject(1, tenantId);
				upsert.setString(2, parts[0]);
				upsert.setInt(3, Integer.parseInt(parts[1]));
				upsert.setLong(4, sequence.getValue());
				upsert.addBatch();
			}
			upsert.executeBatch();
		}
		long loaded = System.currentTimeMillis();
		log.info("Loaded {} rows for {} in {} ms", rows.values().stream().mapToInt(Integer::intValue).sum(), tenantSlug, loaded - simulated);

		// The per-entry balance triggers are deferred to the commit; make them speak now.
		try (Statement statement = db.createStatement()) {
			statement.execute("SET CONSTRAINTS ALL IMMEDIATE");
		}
		List<String> broken = new ArrayList<>();
		for (Map.Entry<String, String> check : CHECKS.entrySet()) {
			try (PreparedStatement query = db.prepareStatement(check.getValue())) {
				long parameters = check.getValue().chars().filter(c -> c == '?').count();
				for (int i = 1; i <= parameters; i++) {
					query.setObject(i, tenantId);
				}
				try (ResultSet found = query.executeQuery()) {
					found.next();
					if (found.getLong(1) != 0) {
						broken.add(check.getKey() + ": " + found.getLong(1));
					}
				}
			}
		}
		long verified = System.currentTimeMillis();
		if (!broken.isEmpty()) {
			throw new IllegalStateException("Generated data for " + tenantSlug + " does not reconcile, nothing was written: " + broken);
		}
		db.commit();
		long committed = System.currentTimeMillis();
		log.info("Verified {} checks in {} ms and committed in {} ms", CHECKS.size(), verified - loaded, committed - verified);

		Map<String, Long> orderStatuses = new TreeMap<>();
		sim.orders.forEach(order -> orderStatuses.merge(order.status, 1L, Long::sum));
		Map<String, Long> invoiceStatuses = new TreeMap<>();
		LocalDate asOf = options.asOf();
		sim.invoices.forEach(invoice -> invoiceStatuses.merge(
				invoice.open() > 0 && invoice.due.isBefore(asOf) ? invoice.status() + " (overdue)" : invoice.status(), 1L, Long::sum));
		return new Result(tenantSlug, rows, orderStatuses, invoiceStatuses, simulated - started, loaded - simulated, verified - loaded,
				committed - verified);
	}

	private Context context(Connection db, String tenantSlug, Options options) throws SQLException {
		UUID tenantId;
		String prefix;
		String currency;
		int taxRateBps;
		long approvalLimit;
		// The row lock keeps a second generator run for the same tenant waiting until this one is done.
		try (PreparedStatement query = db.prepareStatement(
				"SELECT id, document_prefix, currency, tax_rate_bps, order_approval_limit, demo FROM tenants WHERE slug = ? FOR UPDATE")) {
			query.setString(1, tenantSlug);
			try (ResultSet row = query.executeQuery()) {
				if (!row.next()) {
					throw new IllegalArgumentException("No tenant with slug " + tenantSlug);
				}
				if (!row.getBoolean("demo")) {
					throw new IllegalStateException("Tenant " + tenantSlug + " is not a demo tenant; mock data is only for demo tenants");
				}
				tenantId = row.getObject("id", UUID.class);
				prefix = row.getString("document_prefix");
				currency = row.getString("currency");
				taxRateBps = row.getInt("tax_rate_bps");
				approvalLimit = row.getLong("order_approval_limit");
			}
		}
		if (number(db, "SELECT count(*) FROM customers WHERE tenant_id = ? AND code LIKE '" + MockSimulation.CUSTOMER_PREFIX + "%'", tenantId) > 0
				|| number(db, "SELECT count(*) FROM items WHERE tenant_id = ? AND sku LIKE '" + MockSimulation.SKU_PREFIX + "%'", tenantId) > 0) {
			throw new IllegalStateException("Tenant " + tenantSlug + " already holds generated data; it is not loaded twice");
		}
		LocalDate from = options.asOf().minusMonths(options.months());
		if (number(db, "SELECT count(*) FROM fiscal_periods WHERE tenant_id = ? AND status = 'CLOSED' AND make_date(year, month, 1) >= '"
				+ from.withDayOfMonth(1) + "'::date", tenantId) > 0) {
			throw new IllegalStateException("Tenant " + tenantSlug + " has a closed period inside the generated range since " + from);
		}
		Map<String, UUID> users = new LinkedHashMap<>();
		try (PreparedStatement query = db.prepareStatement("SELECT role, user_id FROM memberships WHERE tenant_id = ? ORDER BY created_at, user_id")) {
			query.setObject(1, tenantId);
			try (ResultSet row = query.executeQuery()) {
				while (row.next()) {
					users.putIfAbsent(row.getString(1), row.getObject(2, UUID.class));
				}
			}
		}
		for (String role : List.of("ADMIN", "SALES", "WAREHOUSE", "ACCOUNTING")) {
			if (!users.containsKey(role)) {
				throw new IllegalStateException("Tenant " + tenantSlug + " has no " + role + " member to act in the generated history");
			}
		}
		List<UUID> warehouseIds = new ArrayList<>();
		List<String> warehouseCodes = new ArrayList<>();
		// WH-MAIN and WH-EAST in the demo seed; the returns warehouse stays as it is.
		try (PreparedStatement query = db.prepareStatement(
				"SELECT id, code FROM warehouses WHERE tenant_id = ? ORDER BY (code = 'WH-MAIN') DESC, (code LIKE '%RETURN%'), code LIMIT 2")) {
			query.setObject(1, tenantId);
			try (ResultSet row = query.executeQuery()) {
				while (row.next()) {
					warehouseIds.add(row.getObject(1, UUID.class));
					warehouseCodes.add(row.getString(2));
				}
			}
		}
		if (warehouseIds.size() < 2) {
			throw new IllegalStateException("Tenant " + tenantSlug + " needs two warehouses");
		}
		UUID bankAccountId;
		String bankAccountNo;
		try (PreparedStatement query = db.prepareStatement("SELECT id, account_no FROM bank_accounts WHERE tenant_id = ? ORDER BY account_no LIMIT 1")) {
			query.setObject(1, tenantId);
			try (ResultSet row = query.executeQuery()) {
				if (!row.next()) {
					throw new IllegalStateException("Tenant " + tenantSlug + " has no bank account for deposits");
				}
				bankAccountId = row.getObject(1, UUID.class);
				bankAccountNo = row.getString(2);
			}
		}
		// Locking the counters keeps the application from handing out a number this run is about to use.
		Map<String, Long> sequences = new TreeMap<>();
		try (PreparedStatement query = db.prepareStatement("SELECT doc_type, year, last_value FROM document_sequences WHERE tenant_id = ? FOR UPDATE")) {
			query.setObject(1, tenantId);
			try (ResultSet row = query.executeQuery()) {
				while (row.next()) {
					sequences.put(row.getString(1) + ":" + row.getInt(2), row.getLong(3));
				}
			}
		}
		return new Context(tenantId, prefix, taxRateBps, approvalLimit, currency, users.get("SALES"), users.get("ADMIN"), users.get("WAREHOUSE"),
				users.get("ACCOUNTING"), warehouseIds, warehouseCodes, bankAccountId, bankAccountNo, sequences);
	}

	private static long number(Connection db, String sql, UUID tenantId) throws SQLException {
		try (PreparedStatement query = db.prepareStatement(sql)) {
			query.setObject(1, tenantId);
			try (ResultSet row = query.executeQuery()) {
				row.next();
				return row.getLong(1);
			}
		}
	}

	private static long[] reserve(Connection db, String table, int count) throws SQLException {
		long[] ids = new long[count];
		if (count == 0) {
			return ids;
		}
		try (PreparedStatement query = db.prepareStatement(
				"SELECT nextval(pg_get_serial_sequence('" + table + "', 'id')) FROM generate_series(1, ?)")) {
			query.setInt(1, count);
			query.setFetchSize(10_000);
			try (ResultSet row = query.executeQuery()) {
				for (int i = 0; i < count; i++) {
					row.next();
					ids[i] = row.getLong(1);
				}
			}
		}
		java.util.Arrays.sort(ids);
		return ids;
	}

	private static void copy(Connection db, Map<String, Integer> rows, String table, String columns, Tab tab) throws SQLException {
		rows.put(table, tab.rows);
		if (tab.rows == 0) {
			return;
		}
		try {
			db.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY " + table + " (" + columns + ") FROM STDIN", new StringReader(tab.text.toString()));
		} catch (java.io.IOException e) {
			throw new SQLException("COPY into " + table + " failed", e);
		}
	}

	private static Map<String, String> checks() {
		Map<String, String> checks = new LinkedHashMap<>();
		// The ledger against the documents: the figures of BillingIntegrationTest.theBooksOfEveryTenantBalanceAndReconcile.
		checks.put("debits and credits differ", "SELECT coalesce(sum(debit) - sum(credit), 0) FROM journal_lines WHERE tenant_id = ?");
		checks.put("receivables (1200) differ from open invoices", """
				SELECT (SELECT coalesce(sum(debit - credit), 0) FROM journal_lines WHERE tenant_id = ? AND account_code = '1200')
				     - (SELECT coalesce(sum(total - paid_amount - credited_amount), 0) FROM invoices WHERE tenant_id = ?)""");
		checks.put("advances (2200) differ from unapplied receipts", """
				SELECT (SELECT coalesce(sum(credit - debit), 0) FROM journal_lines WHERE tenant_id = ? AND account_code = '2200')
				     - (SELECT coalesce(sum(amount - applied_amount), 0) FROM receipts WHERE tenant_id = ? AND reversed_at IS NULL)""");
		checks.put("cash (1100) differs from standing bank receipts", """
				SELECT (SELECT coalesce(sum(debit - credit), 0) FROM journal_lines WHERE tenant_id = ? AND account_code = '1100')
				     - (SELECT coalesce(sum(amount), 0) FROM receipts
				        WHERE tenant_id = ? AND reversed_at IS NULL AND payment_attempt_id IS NULL)""");
		checks.put("gateway clearing (1150) differs from standing gateway receipts", """
				SELECT (SELECT coalesce(sum(debit - credit), 0) FROM journal_lines WHERE tenant_id = ? AND account_code = '1150')
				     - (SELECT coalesce(sum(amount), 0) FROM receipts
				        WHERE tenant_id = ? AND reversed_at IS NULL AND payment_attempt_id IS NOT NULL)""");
		checks.put("entries that do not balance", """
				SELECT count(*) FROM (SELECT entry_id FROM journal_lines WHERE tenant_id = ? GROUP BY entry_id
				                      HAVING sum(debit) <> sum(credit) OR count(*) < 2) x""");
		checks.put("entries without lines", """
				SELECT count(*) FROM journal_entries e WHERE e.tenant_id = ?
				    AND NOT EXISTS (SELECT 1 FROM journal_lines l WHERE l.tenant_id = e.tenant_id AND l.entry_id = e.id)""");
		checks.put("invoices whose paid amount is not the sum of their applications", """
				SELECT count(*) FROM invoices i LEFT JOIN (SELECT invoice_id, sum(amount) AS amount FROM receipt_applications
				    WHERE tenant_id = ? GROUP BY invoice_id) a ON a.invoice_id = i.id
				WHERE i.tenant_id = ? AND i.paid_amount <> coalesce(a.amount, 0)""");
		checks.put("invoices whose credited amount is not the sum of their credit notes", """
				SELECT count(*) FROM invoices i LEFT JOIN (SELECT invoice_id, sum(total) AS total FROM credit_notes
				    WHERE tenant_id = ? GROUP BY invoice_id) n ON n.invoice_id = i.id
				WHERE i.tenant_id = ? AND i.credited_amount <> coalesce(n.total, 0)""");
		checks.put("receipts whose applied amount is not the sum of their applications", """
				SELECT count(*) FROM receipts r LEFT JOIN (SELECT receipt_id, sum(amount) AS amount FROM receipt_applications
				    WHERE tenant_id = ? GROUP BY receipt_id) a ON a.receipt_id = r.id
				WHERE r.tenant_id = ? AND r.applied_amount <> coalesce(a.amount, 0)""");
		checks.put("order lines whose invoiced quantity is not what their standing invoices carry", """
				SELECT count(*) FROM sales_order_lines l
				LEFT JOIN (SELECT order_line_id, sum(quantity) AS quantity FROM invoice_lines WHERE tenant_id = ? GROUP BY order_line_id) i
				    ON i.order_line_id = l.id
				LEFT JOIN (SELECT il.order_line_id, sum(cl.quantity) AS quantity FROM credit_note_lines cl
				    JOIN credit_notes n ON n.id = cl.credit_note_id AND n.kind = 'VOID'
				    JOIN invoice_lines il ON il.id = cl.invoice_line_id WHERE cl.tenant_id = ? GROUP BY il.order_line_id) v
				    ON v.order_line_id = l.id
				WHERE l.tenant_id = ? AND l.invoiced_qty <> coalesce(i.quantity, 0) - coalesce(v.quantity, 0)""");
		checks.put("order lines whose shipped quantity is not the sum of their shipment lines", """
				SELECT count(*) FROM sales_order_lines l
				LEFT JOIN (SELECT order_line_id, sum(quantity) AS quantity FROM shipment_lines WHERE tenant_id = ? GROUP BY order_line_id) s
				    ON s.order_line_id = l.id
				WHERE l.tenant_id = ? AND l.shipped_qty <> coalesce(s.quantity, 0)""");
		checks.put("order lines whose returned quantity is not the sum of their return lines", """
				SELECT count(*) FROM sales_order_lines l
				LEFT JOIN (SELECT sl.order_line_id, sum(rl.quantity) AS quantity FROM sales_return_lines rl
				    JOIN shipment_lines sl ON sl.id = rl.shipment_line_id WHERE rl.tenant_id = ? GROUP BY sl.order_line_id) r
				    ON r.order_line_id = l.id
				WHERE l.tenant_id = ? AND l.returned_qty <> coalesce(r.quantity, 0)""");
		checks.put("processed bank events without exactly one receipt", """
				SELECT count(*) FROM bank_events e WHERE e.tenant_id = ? AND e.status = 'PROCESSED' AND e.source <> 'TOSS'
				    AND (SELECT count(*) FROM receipts r WHERE r.bank_event_id = e.id) <> 1""");
		// The stock ledger: a balance is what its movements add up to, and what the last movement says.
		checks.put("stock balances that are not the sum of their movements", """
				SELECT count(*) FROM stock_balances b
				LEFT JOIN (SELECT item_id, warehouse_id,
				        sum(CASE type WHEN 'SHIPMENT' THEN -quantity WHEN 'RESERVE' THEN 0 WHEN 'RELEASE' THEN 0 ELSE quantity END) AS on_hand,
				        sum(CASE type WHEN 'RESERVE' THEN quantity WHEN 'RELEASE' THEN -quantity WHEN 'SHIPMENT' THEN -quantity ELSE 0 END) AS reserved
				    FROM stock_movements WHERE tenant_id = ? GROUP BY item_id, warehouse_id) m
				    ON m.item_id = b.item_id AND m.warehouse_id = b.warehouse_id
				WHERE b.tenant_id = ? AND (b.on_hand <> coalesce(m.on_hand, 0) OR b.reserved <> coalesce(m.reserved, 0))""");
		checks.put("stock balances that differ from their last movement", """
				SELECT count(*) FROM stock_balances b
				JOIN (SELECT DISTINCT ON (item_id, warehouse_id) item_id, warehouse_id, on_hand_after, reserved_after
				    FROM stock_movements WHERE tenant_id = ? ORDER BY item_id, warehouse_id, id DESC) m
				    ON m.item_id = b.item_id AND m.warehouse_id = b.warehouse_id
				WHERE b.tenant_id = ? AND (b.on_hand <> m.on_hand_after OR b.reserved <> m.reserved_after)""");
		checks.put("reserved stock that is not what open order lines hold", """
				SELECT count(*) FROM stock_balances b
				LEFT JOIN (SELECT l.item_id, o.warehouse_id, sum(l.reserved_qty) AS reserved FROM sales_order_lines l
				    JOIN sales_orders o ON o.id = l.order_id WHERE l.tenant_id = ? GROUP BY l.item_id, o.warehouse_id) r
				    ON r.item_id = b.item_id AND r.warehouse_id = b.warehouse_id
				WHERE b.tenant_id = ? AND b.reserved <> coalesce(r.reserved, 0)""");
		// Numbering: no gaps and no duplicates, and the counter stands at the highest number given out.
		for (String[] doc : new String[][] {{"SO", "sales_orders", "order_no"}, {"SH", "shipments", "shipment_no"}, {"RT", "sales_returns", "return_no"},
				{"IV", "invoices", "invoice_no"}, {"CN", "credit_notes", "credit_no"}, {"RC", "receipts", "receipt_no"}}) {
			checks.put("numbering of " + doc[0] + " has gaps or disagrees with its counter", """
					SELECT count(*) FROM (SELECT substring(%2$s FROM '([0-9]{4})-[0-9]+$')::int AS year, count(*) AS issued,
					        count(DISTINCT %2$s) AS distinct_numbers, max(substring(%2$s FROM '([0-9]+)$')::bigint) AS highest
					    FROM %1$s WHERE tenant_id = ? GROUP BY 1) d
					FULL JOIN (SELECT year, last_value FROM document_sequences WHERE tenant_id = ? AND doc_type = '%3$s') s ON s.year = d.year
					WHERE d.issued IS DISTINCT FROM s.last_value OR d.highest IS DISTINCT FROM s.last_value
					    OR d.distinct_numbers IS DISTINCT FROM s.last_value""".formatted(doc[1], doc[2], doc[0]));
		}
		// Segregation of duties, and an audit row for every document.
		checks.put("orders approved by the person who wrote or submitted them", """
				SELECT count(*) FROM sales_orders WHERE tenant_id = ? AND approved_by IS NOT NULL
				    AND (approved_by = created_by OR approved_by = submitted_by)""");
		checks.put("orders that needed approval and went on without one", """
				SELECT count(*) FROM sales_orders WHERE tenant_id = ? AND coalesce(approval_reasons, '') <> '' AND approved_by IS NULL
				    AND status IN ('CONFIRMED', 'PARTIALLY_SHIPPED', 'SHIPPED', 'CLOSED')""");
		checks.put("orders without an audit row", """
				SELECT count(*) FROM sales_orders o WHERE o.tenant_id = ? AND NOT EXISTS (SELECT 1 FROM audit_log a
				    WHERE a.tenant_id = o.tenant_id AND a.target_type = 'SALES_ORDER' AND a.target_id = o.id::text)""");
		checks.put("invoices without an audit row", """
				SELECT count(*) FROM invoices i WHERE i.tenant_id = ? AND NOT EXISTS (SELECT 1 FROM audit_log a
				    WHERE a.tenant_id = i.tenant_id AND a.target_type = 'INVOICE' AND a.target_id = i.id::text)""");
		checks.put("receipts without an audit row", """
				SELECT count(*) FROM receipts r WHERE r.tenant_id = ? AND NOT EXISTS (SELECT 1 FROM audit_log a
				    WHERE a.tenant_id = r.tenant_id AND a.target_type = 'RECEIPT' AND a.target_id = r.id::text)""");
		return checks;
	}
}
