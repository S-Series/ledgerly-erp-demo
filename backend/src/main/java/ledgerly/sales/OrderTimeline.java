package ledgerly.sales;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.platform.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What happened to one order, in order: every audit row about it, with the shipment or return
 * document attached to the entry that posted it. Nothing is stored for this view; it is read from
 * the audit log and the documents each time.
 */
@Service
public class OrderTimeline {
	public record DocumentLine(String sku, String itemName, long quantity) {}

	/** {@code type} is SHIPMENT or RETURN. */
	public record Document(String type, UUID id, String number, List<DocumentLine> lines) {}

	/** {@code fromStatus} and {@code toStatus} are null for entries that did not change the status. */
	public record Entry(Instant at, String action, UUID actorUserId, String actorName, String fromStatus, String toStatus,
			String reason, String requestId, String detail, Document document) {}

	private final AuditLog auditLog;
	private final ShipmentService shipments;
	private final JdbcTemplate jdbc;
	private final JsonMapper json;

	OrderTimeline(AuditLog auditLog, ShipmentService shipments, JdbcTemplate jdbc, JsonMapper json) {
		this.auditLog = auditLog;
		this.shipments = shipments;
		this.jdbc = jdbc;
		this.json = json;
	}

	@Transactional(readOnly = true)
	public List<Entry> of(UUID orderId) {
		Map<String, Document> documents = new HashMap<>();
		shipments.shipments(orderId).forEach(s -> documents.put(s.shipmentNo(), new Document("SHIPMENT", s.id(), s.shipmentNo(),
				s.lines().stream().map(l -> new DocumentLine(l.sku(), l.itemName(), l.quantity())).toList())));
		shipments.returns(orderId).forEach(r -> documents.put(r.returnNo(), new Document("RETURN", r.id(), r.returnNo(),
				r.lines().stream().map(l -> new DocumentLine(l.sku(), l.itemName(), l.quantity())).toList())));

		List<AuditLog.Entry> history = auditLog.history(SalesOrderService.TARGET, orderId.toString());
		Map<UUID, String> names = names(history);
		List<Entry> entries = new ArrayList<>();
		for (AuditLog.Entry row : history) {
			JsonNode before = row.beforeState() == null ? null : json.readTree(row.beforeState());
			JsonNode after = row.afterState() == null ? null : json.readTree(row.afterState());
			String from = text(before, "status");
			String to = text(after, "status");
			boolean changed = to != null && !to.equals(from);
			String documentNo = text(after, "documentNo");
			entries.add(new Entry(row.createdAt(), row.action(), row.actorUserId(), names.get(row.actorUserId()),
					changed ? from : null, changed ? to : null, text(after, "reason"), row.requestId(), row.afterState(),
					documentNo == null ? null : documents.get(documentNo)));
		}
		return entries;
	}

	private Map<UUID, String> names(List<AuditLog.Entry> history) {
		Set<UUID> ids = new HashSet<>();
		history.forEach(row -> ids.add(row.actorUserId()));
		Map<UUID, String> names = new HashMap<>();
		if (ids.isEmpty()) {
			return names;
		}
		TenantContext.required();
		jdbc.query("SELECT id, display_name FROM app_users WHERE id IN (" + String.join(", ", Collections.nCopies(ids.size(), "?")) + ")",
				rs -> {
					names.put(rs.getObject("id", UUID.class), rs.getString("display_name"));
				}, ids.toArray());
		return names;
	}

	private static String text(JsonNode node, String field) {
		return node == null || node.get(field) == null || node.get(field).isNull() ? null : node.get(field).asString();
	}
}