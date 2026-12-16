package ledgerly.bank;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;
import ledgerly.billing.ReceiptService;
import ledgerly.billing.ReceiptService.Deposit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Books the mock bank's deposit notifications: one notification, one receipt. */
@Component
class MockBankInbox implements InboxHandler {
	private static final long MAX_AMOUNT = 10_000_000_000_000L;

	private final JdbcTemplate jdbc;
	private final ReceiptService receipts;
	private final JsonMapper json;

	MockBankInbox(JdbcTemplate jdbc, ReceiptService receipts, JsonMapper json) {
		this.jdbc = jdbc;
		this.receipts = receipts;
		this.json = json;
	}

	@Override
	public String source() {
		return BankWebhookController.SOURCE;
	}

	/** The bank's notification is itself the fact, signed by the bank; there is nothing to ask anybody. */
	@Override
	public Runnable prepare(long eventId, UUID tenantId, String payload) {
		return () -> receipts.book(parse(eventId, tenantId, payload));
	}

	/** Reads the mock bank's notification format into the source-independent {@link Deposit}. */
	private Deposit parse(long eventId, UUID tenantId, String payload) {
		JsonNode node;
		try {
			node = json.readTree(payload);
		} catch (JacksonException e) {
			throw new UnusableEvent("INVALID_PAYLOAD: not JSON");
		}
		JsonNode amount = node.path("amount");
		if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0 || amount.asLong() > MAX_AMOUNT) {
			throw new UnusableEvent("INVALID_PAYLOAD: amount must be a positive whole number");
		}
		LocalDate valueDate;
		try {
			valueDate = LocalDate.parse(node.path("valueDate").asString(""));
		} catch (DateTimeParseException e) {
			throw new UnusableEvent("INVALID_PAYLOAD: valueDate must be a date");
		}
		Map<String, Object> account = jdbc.queryForList("""
				SELECT b.id, t.currency FROM bank_accounts b JOIN tenants t ON t.id = b.tenant_id
				WHERE b.tenant_id = ? AND b.account_no = ?""", tenantId, node.path("accountNo").asString("")).stream()
				.findFirst().orElseThrow(() -> new UnusableEvent("UNKNOWN_ACCOUNT"));
		String currency = node.path("currency").asString("");
		if (!currency.equals(String.valueOf(account.get("currency")).strip())) {
			throw new UnusableEvent("CURRENCY_MISMATCH: " + currency);
		}
		return Deposit.fromBank(source(), node.path("eventId").asString(""), eventId, (UUID) account.get("id"), amount.asLong(),
				valueDate, text(node, "payerName", 100), text(node, "memo", 200));
	}

	private static String text(JsonNode node, String field, int max) {
		String value = node.path(field).isString() ? node.path(field).asString().strip() : "";
		return value.isEmpty() ? null : value.length() > max ? value.substring(0, max) : value;
	}
}