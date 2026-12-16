package ledgerly.mockdata;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.UUID;
import ledgerly.platform.Idempotency;
import ledgerly.platform.SystemActor;

/**
 * The business of one tenant over a stretch of time, played out in memory. Nothing here touches
 * the database: the result is a set of rows, and {@link MockDataGenerator} loads them.
 *
 * <p>This is a second implementation of the rules the domain services enforce (allocation, the
 * approval rule, shipping only what is reserved, the cumulative tax share on invoices and credit
 * notes, matching deposits, releasing money when an invoice is credited, mirror entries on a
 * reversal). It exists because the services stamp everything with the current time, so eighteen
 * months of history cannot come out of them. Because it is a second implementation it can be
 * wrong in ways the services are not; that is why the generator checks the loaded rows against
 * the ledgers before it commits.
 *
 * <p>Time moves through a queue of events. An order's future (submit, approve, ship, invoice, pay)
 * is scheduled when the step before it happens, and whatever falls after the end of the period is
 * simply never played. That is what leaves recent orders in every intermediate state.
 */
final class MockSimulation {
	static final String REQUEST_ID = "mock-data";
	static final String CUSTOMER_PREFIX = "MC-";
	static final String SKU_PREFIX = "MK-";
	static final String BANK_SOURCE = "MOCKBANK";
	private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

	record Context(UUID tenantId, String prefix, int taxRateBps, long approvalLimit, String currency, UUID sales, UUID admin,
			UUID warehouse, UUID accounting, List<UUID> warehouseIds, List<String> warehouseCodes, UUID bankAccountId,
			String bankAccountNo, Map<String, Long> sequences) {}

	// --- State --------------------------------------------------------------------------------

	static final class Item {
		UUID id;
		String sku;
		String name;
		String unit;
		long price;
		long cost;
		double weight;
		long weeklyDemand;
	}

	static final class Customer {
		UUID id;
		String code;
		String name;
		long creditLimit;
		int terms;
		/** 0 pays on time, 1 pays late, 2 pays very late or not at all. */
		int profile;
		final List<Order> orders = new ArrayList<>();
		final List<Invoice> invoices = new ArrayList<>();
	}

	static final class Stock {
		long onHand;
		long reserved;
		Instant updatedAt;
	}

	static final class Line {
		UUID id;
		int lineNo;
		Item item;
		long quantity;
		long reserved;
		long shipped;
		long returned;
		long invoiced;
		long credited;
	}

	static final class Order {
		UUID id;
		String orderNo;
		Customer customer;
		int warehouse;
		String status = "DRAFT";
		long subtotal;
		long tax;
		long total;
		String note;
		List<String> reasons = List.of();
		boolean reasonsSet;
		Instant submittedAt;
		UUID approvedBy;
		Instant approvedAt;
		String rejectionReason;
		String closeReason;
		Instant closedAt;
		int version;
		Instant createdAt;
		Instant updatedAt;
		final List<Line> lines = new ArrayList<>();
		final List<Invoice> invoices = new ArrayList<>();
	}

	static final class ShipmentLine {
		UUID id;
		Line line;
		long quantity;
		long returned;
	}

	static final class Shipment {
		UUID id;
		String shipmentNo;
		Order order;
		final List<ShipmentLine> lines = new ArrayList<>();
	}

	static final class InvoiceLine {
		UUID id;
		Line line;
		long quantity;
		long credited;
	}

	static final class Invoice {
		UUID id;
		String invoiceNo;
		Order order;
		LocalDate date;
		LocalDate due;
		long subtotal;
		long tax;
		long total;
		long paid;
		long credited;
		long creditedSubtotal;
		long creditedTax;
		long voidSubtotal;
		long voidTax;
		UUID key;
		String hash;
		Instant createdAt;
		final List<InvoiceLine> lines = new ArrayList<>();
		/** Net applied per receipt, and when each receipt last touched this invoice. */
		final Map<Receipt, Long> applied = new LinkedHashMap<>();
		final Map<Receipt, Instant> touched = new HashMap<>();

		long open() {
			return total - paid - credited;
		}

		String status() {
			return credited == total ? "VOID" : paid + credited == total ? "PAID" : paid + credited > 0 ? "PARTIALLY_PAID" : "OPEN";
		}
	}

	static final class Receipt {
		UUID id;
		String receiptNo;
		int bankEvent;
		Customer customer;
		LocalDate date;
		long amount;
		long applied;
		String payer;
		String memo;
		Instant reversedAt;
		String reversalReason;
		int version;
		Instant createdAt;
		final List<Entry> entries = new ArrayList<>();
		final Map<Invoice, Long> net = new LinkedHashMap<>();

		String status() {
			return reversedAt != null ? "REVERSED" : applied == amount ? "APPLIED" : applied > 0 ? "PARTIALLY_APPLIED" : "UNMATCHED";
		}
	}

	record EntryLine(String account, long debit, long credit) {}

	static final class Entry {
		int index;
		LocalDate date;
		String description;
		String sourceType;
		String sourceId;
		Entry reverses;
		boolean reversed;
		UUID createdBy;
		Instant createdAt;
		List<EntryLine> lines;
	}

	record BankEvent(String eventId, String payload, Instant at) {}

	/** {@code bankEvent} is set when the state carries a bank event id, which is only known at load time. */
	record Audit(Instant at, UUID actor, String action, String targetType, String targetId, Map<String, Object> before,
			Map<String, Object> after, Integer bankEvent) {}

	private record Event(Instant at, long seq, Runnable action) {}

	private final Context context;
	private final MockDataGenerator.Options options;
	private final SplittableRandom random;
	private final Instant start;
	private final Instant end;
	private final PriorityQueue<Event> queue = new PriorityQueue<>(Comparator.comparing(Event::at).thenComparingLong(Event::seq));
	private long sequence;

	final List<Item> items = new ArrayList<>();
	final List<Customer> customers = new ArrayList<>();
	final Map<String, Stock> stock = new LinkedHashMap<>();
	final List<Order> orders = new ArrayList<>();
	final List<Invoice> invoices = new ArrayList<>();
	final List<Receipt> receipts = new ArrayList<>();
	final List<Entry> entries = new ArrayList<>();
	final List<BankEvent> bankEvents = new ArrayList<>();
	final List<Audit> audits = new ArrayList<>();
	final Map<String, Long> sequences = new TreeMap<>();
	final Tab movements = new Tab();
	final Tab shipments = new Tab();
	final Tab shipmentLines = new Tab();
	final Tab returns = new Tab();
	final Tab returnLines = new Tab();
	final Tab creditNotes = new Tab();
	final Tab creditNoteLines = new Tab();
	final Tab applications = new Tab();
	private double itemWeightTotal;
	private double customerWeightTotal;

	MockSimulation(Context context, MockDataGenerator.Options options) {
		this.context = context;
		this.options = options;
		this.random = new SplittableRandom(options.seed() ^ context.tenantId().getMostSignificantBits());
		this.end = options.asOf().atTime(9, 0).atZone(ZONE).toInstant();
		this.start = options.asOf().minusMonths(options.months()).atTime(9, 0).atZone(ZONE).toInstant();
		this.sequences.putAll(context.sequences());
	}

	Instant end() {
		return end;
	}

	// --- Running ------------------------------------------------------------------------------

	void run() {
		masterData();
		schedule(start, () -> replenish(start, true));
		// Four days short of the end, so that moving an order into working hours never pushes it past the end.
		long span = Duration.between(start, end).toSeconds() - 4 * 86_400L;
		List<Instant> created = new ArrayList<>();
		for (int i = 0; i < options.orders(); i++) {
			// Slightly more orders towards the present, as a growing business would have.
			double position = Math.pow(random.nextDouble(), 0.85);
			created.add(businessTime(start.plusSeconds((long) (position * span)).plusSeconds(3600)));
		}
		created.sort(Comparator.naturalOrder());
		for (Instant at : created) {
			schedule(at, () -> createOrder(at));
		}
		for (Instant week = start.plus(Duration.ofDays(7)); week.isBefore(end); week = week.plus(Duration.ofDays(7))) {
			Instant at = week;
			schedule(at, () -> replenish(at, false));
		}
		for (Instant month = start.plus(Duration.ofDays(30)); month.isBefore(end); month = month.plus(Duration.ofDays(30))) {
			Instant at = month.plusSeconds(7200);
			schedule(at, () -> stockCount(at));
		}
		while (!queue.isEmpty()) {
			queue.poll().action().run();
		}
	}

	private void schedule(Instant at, Runnable action) {
		if (at.isBefore(end)) {
			queue.add(new Event(at, sequence++, action));
		}
	}

	/** A moment between {@code minHours} and {@code maxHours} later, moved into working hours. */
	private Instant later(Instant from, double minHours, double maxHours) {
		long seconds = (long) ((minHours + random.nextDouble() * (maxHours - minHours)) * 3600) + 1;
		Instant at = businessTime(from.plusSeconds(seconds));
		return at.isAfter(from) ? at : from.plusSeconds(60);
	}

	private Instant businessTime(Instant at) {
		ZonedDateTime time = at.atZone(ZONE);
		if (time.getHour() < 9 || time.getHour() >= 18) {
			time = (time.getHour() >= 18 ? time.plusDays(1) : time).with(LocalTime.of(9, 0)).plusSeconds(random.nextInt(8 * 3600));
		}
		while (time.getDayOfWeek() == DayOfWeek.SATURDAY || time.getDayOfWeek() == DayOfWeek.SUNDAY) {
			time = time.plusDays(1);
		}
		return time.toInstant();
	}

	private static LocalDate date(Instant at) {
		return at.atZone(ZONE).toLocalDate();
	}

	private UUID uuid() {
		return new UUID((random.nextLong() & 0xFFFFFFFFFFFF0FFFL) | 0x4000L, (random.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L);
	}

	private boolean chance(double probability) {
		return random.nextDouble() < probability;
	}

	private String next(String docType, Instant at) {
		int year = at.atZone(ZONE).getYear();
		long value = sequences.merge(docType + ":" + year, 1L, Long::sum);
		return (context.prefix().isEmpty() ? "" : context.prefix() + "-") + docType + "-" + year + "-" + String.format("%06d", value);
	}

	// --- Master data --------------------------------------------------------------------------

	private static final String[][] CATEGORIES = {
			{"BEV", "BOX", "샘물", "보리차", "옥수수차", "탄산수", "캔커피", "식혜", "유자차", "매실음료", "두유", "과일주스"},
			{"SNK", "BOX", "쌀과자", "김스낵", "견과 믹스", "초코바", "건빵", "약과", "곡물바", "감자칩", "젤리", "크래커"},
			{"NDL", "BOX", "칼국수면", "소면", "쌀국수", "당면", "우동면", "메밀면", "컵라면", "떡국떡", "수제비", "냉면"},
			{"SAU", "EA", "간장", "고추장", "된장", "참기름", "식초", "올리고당", "굴소스", "쌈장", "맛술", "케첩"},
			{"FRZ", "PACK", "냉동만두", "냉동볶음밥", "냉동새우", "냉동피자", "냉동돈가스", "어묵", "냉동과일", "떡갈비", "냉동완자", "핫도그"},
			{"HHD", "EA", "주방세제", "세탁세제", "섬유유연제", "손세정제", "물티슈", "두루마리 휴지", "키친타월", "고무장갑", "수세미", "위생백"},
			{"CLN", "EA", "락스", "유리세정제", "바닥세정제", "탈취제", "청소포", "대걸레", "빗자루 세트", "쓰레받기", "분무기", "배수구 세정제"},
			{"OFC", "PACK", "복사용지", "볼펜", "형광펜", "포스트잇", "파일철", "스테이플러 심", "클립", "네임펜", "수정테이프", "견출지"},
			{"PKG", "PACK", "포장 테이프", "택배 상자", "에어캡", "비닐봉투", "종이봉투", "아이스팩", "스티로폼 상자", "끈", "완충재", "라벨 스티커"},
			{"KIT", "EA", "종이컵", "나무젓가락", "일회용 숟가락", "빨대", "알루미늄 포일", "랩", "도시락 용기", "냅킨", "이쑤시개", "머그컵"}};
	private static final String[] SIZES = {"소", "중", "대", "특대", "업소용"};
	private static final String[] NAME_HEADS = {"가람", "나래", "다온", "라온", "마루", "바른", "새봄", "아름", "자람", "차오름", "하늘", "한빛",
			"푸른들", "큰솔", "초록", "참솔", "은하수", "여울", "솔바람", "별빛", "가온", "다솜", "미르", "보람", "슬기", "예솔", "온새미", "이든", "잎새",
			"초롱", "큰별", "튼튼", "파랑", "하람", "해솔", "단비", "도담", "늘봄", "새솔", "윤슬"};
	private static final String[] NAME_TAILS = {"마트", "편의점", "식자재", "카페", "슈퍼", "급식센터", "문구", "약국", "어린이집", "상회", "식당",
			"학원", "베이커리", "캠핑장", "독서실", "유통", "상사", "푸드", "분식", "정육점", "반찬가게", "게스트하우스", "피트니스", "사무용품", "도시락"};
	private static final int[] TERMS = {0, 15, 30, 30, 30, 45, 60};

	private void masterData() {
		double weeks = Math.max(1, Duration.between(start, end).toDays() / 7.0);
		for (int i = 0; i < options.items(); i++) {
			String[] category = CATEGORIES[i % CATEGORIES.length];
			int within = i / CATEGORIES.length;
			Item item = new Item();
			item.id = uuid();
			item.sku = SKU_PREFIX + category[0] + "-" + String.format("%04d", within + 1);
			item.name = "가상 " + category[2 + within % 10] + " " + SIZES[(within / 10) % SIZES.length]
					+ (within >= 50 ? " " + (within / 50 + 1) + "호" : "");
			item.unit = category[1];
			item.price = 1_000 + 100L * random.nextInt(1, 600) * (chance(0.1) ? 2 : 1);
			item.cost = Math.max(10, item.price * random.nextInt(55, 81) / 100 / 10 * 10);
			item.weight = 1.0 / (1 + i * 0.03);
			itemWeightTotal += item.weight;
			items.add(item);
		}
		for (Item item : items) {
			double share = item.weight / itemWeightTotal;
			item.weeklyDemand = Math.max(1, Math.round(options.orders() * 3.0 * 5.5 * share / weeks / 2));
		}
		for (int i = 0; i < options.customers(); i++) {
			Customer customer = new Customer();
			customer.id = uuid();
			customer.code = CUSTOMER_PREFIX + String.format("%04d", i + 1);
			customer.name = "가상 " + NAME_HEADS[i % NAME_HEADS.length] + NAME_TAILS[(i / NAME_HEADS.length * 7 + i) % NAME_TAILS.length]
					+ " " + (i + 1) + "호점";
			customer.creditLimit = 1_000_000L * new int[] {3, 5, 8, 10, 15, 20, 30, 60}[random.nextInt(8)];
			customer.terms = TERMS[random.nextInt(TERMS.length)];
			double profile = random.nextDouble();
			customer.profile = profile < 0.70 ? 0 : profile < 0.92 ? 1 : 2;
			customers.add(customer);
			customerWeightTotal += 1.0 / (1 + i * 0.02);
		}
	}

	private Item pickItem() {
		double target = random.nextDouble() * itemWeightTotal;
		for (Item item : items) {
			target -= item.weight;
			if (target <= 0) {
				return item;
			}
		}
		return items.get(items.size() - 1);
	}

	private Customer pickCustomer() {
		double target = random.nextDouble() * customerWeightTotal;
		for (int i = 0; i < customers.size(); i++) {
			target -= 1.0 / (1 + i * 0.02);
			if (target <= 0) {
				return customers.get(i);
			}
		}
		return customers.get(customers.size() - 1);
	}

	// --- Stock --------------------------------------------------------------------------------

	private Stock stock(Item item, int warehouse) {
		return stock.computeIfAbsent(item.id + ":" + warehouse, key -> new Stock());
	}

	private void move(Instant at, Item item, int warehouse, String type, long quantity, String reason, String referenceType,
			String referenceId, UUID key, UUID actor) {
		Stock balance = stock(item, warehouse);
		switch (type) {
			case "RECEIPT", "ADJUSTMENT", "RETURN" -> balance.onHand += quantity;
			case "RESERVE" -> balance.reserved += quantity;
			case "RELEASE" -> balance.reserved -= quantity;
			case "SHIPMENT" -> {
				balance.onHand -= quantity;
				balance.reserved -= quantity;
			}
			default -> throw new IllegalStateException(type);
		}
		if (balance.onHand < 0 || balance.reserved < 0 || balance.reserved > balance.onHand) {
			throw new IllegalStateException("The simulation broke stock of " + item.sku + ": " + balance.onHand + " / " + balance.reserved);
		}
		balance.updatedAt = at;
		UUID warehouseId = context.warehouseIds().get(warehouse);
		String canonical = String.join("\n", type, String.valueOf(item.id), String.valueOf(warehouseId), Long.toString(quantity),
				String.valueOf(reason), String.valueOf(referenceType), String.valueOf(referenceId));
		movements.row(context.tenantId(), item.id, warehouseId, type, quantity, balance.onHand, balance.reserved, reason, referenceType,
				referenceId, key, sha256(canonical), actor, REQUEST_ID, at);
	}

	/** The weekly delivery: whatever has run low is topped up. Now and then a delivery does not come. */
	private void replenish(Instant at, boolean first) {
		for (int warehouse = 0; warehouse < 2; warehouse++) {
			for (Item item : items) {
				Stock balance = stock(item, warehouse);
				long free = balance.onHand - balance.reserved;
				if (first || (free < item.weeklyDemand * 2 && !chance(0.04))) {
					long lot = item.weeklyDemand * (first ? 6 : 5) + 5;
					move(at, item, warehouse, "RECEIPT", lot, first ? "기초 입고" : "정기 입고", null, null, uuid(), context.warehouse());
				}
			}
		}
	}

	/** A monthly count that finds a few differences. */
	private void stockCount(Instant at) {
		for (int i = 0; i < 4; i++) {
			Item item = items.get(random.nextInt(items.size()));
			int warehouse = random.nextInt(2);
			Stock balance = stock(item, warehouse);
			long free = balance.onHand - balance.reserved;
			long quantity = chance(0.7) ? -Math.min(free, random.nextInt(1, 4)) : random.nextInt(1, 3);
			if (quantity != 0) {
				move(at, item, warehouse, "ADJUSTMENT", quantity, quantity < 0 ? "재고 실사 차이(파손)" : "재고 실사 차이(과잉)", null, null,
						uuid(), context.warehouse());
			}
		}
	}

	// --- Orders -------------------------------------------------------------------------------

	private void audit(Instant at, UUID actor, String action, String targetType, UUID targetId, Map<String, Object> before,
			Map<String, Object> after) {
		audits.add(new Audit(at, actor, action, targetType, targetId.toString(), before, after, null));
	}

	private static Map<String, Object> map(Object... pairs) {
		Map<String, Object> map = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			map.put((String) pairs[i], pairs[i + 1]);
		}
		return map;
	}

	private void touch(Order order, Instant at) {
		order.version++;
		order.updatedAt = at;
	}

	private void createOrder(Instant at) {
		Order order = new Order();
		order.id = uuid();
		order.customer = pickCustomer();
		order.warehouse = chance(0.6) ? 0 : 1;
		order.createdAt = at;
		order.updatedAt = at;
		int lineCount = new int[] {1, 1, 2, 2, 2, 3, 3, 3, 4, 5}[random.nextInt(10)];
		boolean bulk = chance(0.03);
		Set<UUID> used = new HashSet<>();
		BigInteger subtotal = BigInteger.ZERO;
		List<Map<String, Object>> lineStates = new ArrayList<>();
		while (order.lines.size() < Math.min(lineCount, items.size())) {
			Item item = pickItem();
			if (!used.add(item.id)) {
				continue;
			}
			Line line = new Line();
			line.id = uuid();
			line.lineNo = order.lines.size() + 1;
			line.item = item;
			line.quantity = random.nextInt(1, 11) * (bulk ? random.nextInt(8, 16) : 1);
			order.lines.add(line);
			subtotal = subtotal.add(BigInteger.valueOf(item.price * line.quantity));
			lineStates.add(map("sku", item.sku, "quantity", line.quantity, "unitPrice", item.price));
		}
		order.subtotal = subtotal.longValueExact();
		order.tax = BigInteger.valueOf(order.subtotal).multiply(BigInteger.valueOf(context.taxRateBps())).add(BigInteger.valueOf(5_000))
				.divide(BigInteger.valueOf(10_000)).longValueExact();
		order.total = order.subtotal + order.tax;
		order.note = bulk ? "대량 주문" : null;
		order.orderNo = next("SO", at);
		orders.add(order);
		order.customer.orders.add(order);
		audit(at, context.sales(), "ORDER_CREATED", "SALES_ORDER", order.id, null, map("status", "DRAFT", "orderNo", order.orderNo,
				"customer", order.customer.code, "warehouse", context.warehouseCodes().get(order.warehouse), "taxRateBps",
				context.taxRateBps(), "subtotal", order.subtotal, "tax", order.tax, "total", order.total, "lines", lineStates));

		if (chance(0.02)) {
			Instant cancelAt = later(at, 24, 144);
			schedule(cancelAt, () -> end(order, cancelAt, "CANCELLED", "ORDER_CANCELLED", "작성 후 진행하지 않음", context.sales()));
		} else if (chance(0.01)) {
			// Written and then forgotten: it stays a draft.
			return;
		} else {
			// Most drafts are sent on within two hours; a few are left for days.
			Instant submitAt = chance(0.04) ? later(at, 24, 144) : later(at, 0.1, 2);
			schedule(submitAt, () -> submit(order, submitAt));
		}
	}

	private void submit(Order order, Instant at) {
		if (!order.status.equals("DRAFT")) {
			return;
		}
		Customer customer = order.customer;
		long exposure = 0;
		for (Invoice invoice : customer.invoices) {
			exposure += invoice.open();
		}
		for (Order other : customer.orders) {
			boolean open = Set.of("PENDING_APPROVAL", "CONFIRMED", "PARTIALLY_SHIPPED", "SHIPPED").contains(other.status);
			if (other == order || !(open || other.status.equals("CLOSED"))) {
				continue;
			}
			long unbilled = 0;
			for (Line line : other.lines) {
				unbilled += line.item.price * ((open ? line.quantity : line.shipped) - line.invoiced - (line.returned - line.credited));
			}
			exposure += unbilled + (unbilled * context.taxRateBps() + 5_000) / 10_000;
		}
		List<String> reasons = new ArrayList<>();
		if (order.total > context.approvalLimit()) {
			reasons.add("ORDER_LIMIT");
		}
		if (exposure + order.total > customer.creditLimit) {
			reasons.add("CREDIT_LIMIT");
		}
		String next = reasons.isEmpty() ? "CONFIRMED" : "PENDING_APPROVAL";
		order.status = next;
		order.reasons = reasons;
		order.reasonsSet = true;
		order.submittedAt = at;
		order.rejectionReason = null;
		touch(order, at);
		audit(at, context.sales(), "ORDER_SUBMITTED", "SALES_ORDER", order.id, map("status", "DRAFT"), map("status", next,
				"approvalReasons", reasons, "total", order.total, "approvalLimit", context.approvalLimit(), "creditExposure", exposure,
				"creditLimit", customer.creditLimit));
		if (next.equals("CONFIRMED")) {
			allocate(order, at, context.sales());
			planShipment(order, at);
		} else {
			if (chance(0.03)) {
				// Nobody has decided yet: it waits in the approval queue.
				return;
			}
			Instant decideAt = later(at, 1, 30);
			UUID approver = chance(0.6) ? context.admin() : context.accounting();
			schedule(decideAt, chance(0.88) ? () -> approve(order, decideAt, approver) : () -> reject(order, decideAt, approver));
		}
	}

	private void approve(Order order, Instant at, UUID approver) {
		if (!order.status.equals("PENDING_APPROVAL")) {
			return;
		}
		order.status = "CONFIRMED";
		order.approvedBy = approver;
		order.approvedAt = at;
		touch(order, at);
		audit(at, approver, "ORDER_APPROVED", "SALES_ORDER", order.id, map("status", "PENDING_APPROVAL"),
				map("status", "CONFIRMED", "approvalReasons", order.reasons));
		allocate(order, at, approver);
		planShipment(order, at);
	}

	private void reject(Order order, Instant at, UUID approver) {
		if (!order.status.equals("PENDING_APPROVAL")) {
			return;
		}
		String reason = order.reasons.contains("CREDIT_LIMIT") ? "여신 한도 초과, 미수금 회수 후 재상신" : "수량 재확인 필요";
		order.status = "DRAFT";
		order.rejectionReason = reason;
		touch(order, at);
		audit(at, approver, "ORDER_REJECTED", "SALES_ORDER", order.id, map("status", "PENDING_APPROVAL"), map("status", "DRAFT", "reason", reason));
		Instant cancelAt = later(at, 12, 48);
		schedule(cancelAt, () -> end(order, cancelAt, "CANCELLED", "ORDER_CANCELLED", "승인 반려 후 취소", context.sales()));
	}

	private List<Line> byItem(Order order) {
		List<Line> sorted = new ArrayList<>(order.lines);
		sorted.sort(Comparator.comparing(line -> line.item.id));
		return sorted;
	}

	private boolean allocate(Order order, Instant at, UUID actor) {
		List<Map<String, Object>> allocated = new ArrayList<>();
		boolean any = false;
		for (Line line : byItem(order)) {
			long wanted = line.quantity - line.shipped - line.reserved;
			if (wanted <= 0) {
				continue;
			}
			Stock balance = stock(line.item, order.warehouse);
			long take = Math.max(0, Math.min(wanted, balance.onHand - balance.reserved));
			if (take > 0) {
				move(at, line.item, order.warehouse, "RESERVE", take, null, "SALES_ORDER", order.orderNo, uuid(), actor);
				line.reserved += take;
				any = true;
			}
			allocated.add(map("sku", line.item.sku, "allocated", take, "backordered", wanted - take));
		}
		if (any) {
			audit(at, actor, "ORDER_ALLOCATED", "SALES_ORDER", order.id, null, map("lines", allocated));
		}
		return any;
	}

	private void planShipment(Order order, Instant at) {
		if (chance(0.03)) {
			Instant cancelAt = later(at, 2, 30);
			schedule(cancelAt, () -> end(order, cancelAt, "CANCELLED", "ORDER_CANCELLED", "고객 요청으로 취소", context.sales()));
			return;
		}
		Instant shipAt = later(at, 4, 72);
		boolean inParts = chance(0.12);
		schedule(shipAt, () -> ship(order, shipAt, inParts, 0));
	}

	/** Cancels (nothing shipped) or closes (partly shipped) an order and gives its reservations back. */
	private void end(Order order, Instant at, String next, String action, String reason, UUID actor) {
		Set<String> from = next.equals("CLOSED") ? Set.of("PARTIALLY_SHIPPED") : Set.of("DRAFT", "PENDING_APPROVAL", "CONFIRMED");
		if (!from.contains(order.status)) {
			return;
		}
		long released = 0;
		for (Line line : byItem(order)) {
			if (line.reserved > 0) {
				move(at, line.item, order.warehouse, "RELEASE", line.reserved, null, "SALES_ORDER", order.orderNo, uuid(), actor);
				released += line.reserved;
				line.reserved = 0;
			}
		}
		String before = order.status;
		order.status = next;
		order.closeReason = reason;
		order.closedAt = at;
		touch(order, at);
		audit(at, actor, action, "SALES_ORDER", order.id, map("status", before), map("status", next, "reason", reason, "releasedQuantity", released));
	}

	private void ship(Order order, Instant at, boolean inParts, int attempt) {
		if (!order.status.equals("CONFIRMED") && !order.status.equals("PARTIALLY_SHIPPED")) {
			return;
		}
		// What a warehouse clerk does with a backorder: try to allocate again before picking.
		if (order.lines.stream().anyMatch(line -> line.quantity - line.shipped - line.reserved > 0) && allocate(order, at, context.warehouse())) {
			touch(order, at);
		}
		Map<Line, Long> quantities = new LinkedHashMap<>();
		for (Line line : order.lines) {
			if (line.reserved > 0) {
				quantities.put(line, inParts && attempt == 0 ? Math.max(1, (line.reserved + 1) / 2) : line.reserved);
			}
		}
		if (quantities.isEmpty()) {
			if (attempt < 4) {
				Instant retryAt = later(at, 48, 120);
				schedule(retryAt, () -> ship(order, retryAt, false, attempt + 1));
			} else if (order.status.equals("PARTIALLY_SHIPPED")) {
				end(order, at, "CLOSED", "ORDER_CLOSED", "잔량 납품 불가로 종결", context.sales());
			}
			return;
		}
		Shipment shipment = new Shipment();
		shipment.id = uuid();
		shipment.order = order;
		shipment.shipmentNo = next("SH", at);
		UUID key = uuid();
		List<String> parts = new ArrayList<>(List.of("SHIPMENT", order.id.toString()));
		quantities.entrySet().stream().map(entry -> entry.getKey().id + "=" + entry.getValue()).sorted().forEach(parts::add);
		shipments.row(shipment.id, context.tenantId(), shipment.shipmentNo, order.id, key, Idempotency.hash(parts), context.warehouse(),
				REQUEST_ID, at);
		List<Map<String, Object>> shipped = new ArrayList<>();
		boolean complete = true;
		for (Line line : byItem(order)) {
			long quantity = quantities.getOrDefault(line, 0L);
			complete &= line.shipped + quantity == line.quantity;
			if (quantity == 0) {
				continue;
			}
			line.reserved -= quantity;
			line.shipped += quantity;
			move(at, line.item, order.warehouse, "SHIPMENT", quantity, null, "SHIPMENT", shipment.shipmentNo, Idempotency.derive(key, line.id),
					context.warehouse());
			ShipmentLine shipmentLine = new ShipmentLine();
			shipmentLine.id = uuid();
			shipmentLine.line = line;
			shipmentLine.quantity = quantity;
			shipment.lines.add(shipmentLine);
			shipmentLines.row(shipmentLine.id, context.tenantId(), shipment.id, order.id, line.id, quantity);
			shipped.add(map("sku", line.item.sku, "quantity", quantity));
		}
		String before = order.status;
		order.status = complete ? "SHIPPED" : "PARTIALLY_SHIPPED";
		touch(order, at);
		audit(at, context.warehouse(), "ORDER_SHIPPED", "SALES_ORDER", order.id, map("status", before),
				map("status", order.status, "documentNo", shipment.shipmentNo, "lines", shipped));

		Instant invoiceAt = later(at, 2, 48);
		schedule(invoiceAt, () -> invoice(order, invoiceAt, true));
		if (!complete) {
			if (chance(0.06)) {
				Instant closeAt = later(at, 72, 240);
				schedule(closeAt, () -> end(order, closeAt, "CLOSED", "ORDER_CLOSED", "잔량 주문 취소", context.sales()));
			} else {
				Instant nextAt = later(at, 24, 120);
				schedule(nextAt, () -> ship(order, nextAt, false, attempt + 1));
			}
		}
		if (chance(0.04)) {
			Instant returnAt = later(at, 48, 480);
			schedule(returnAt, () -> returnGoods(shipment, returnAt));
		}
	}

	private void returnGoods(Shipment shipment, Instant at) {
		Order order = shipment.order;
		List<ShipmentLine> candidates = shipment.lines.stream().filter(line -> line.quantity > line.returned).toList();
		if (candidates.isEmpty()) {
			return;
		}
		ShipmentLine chosen = candidates.get(random.nextInt(candidates.size()));
		long quantity = random.nextLong(1, Math.max(1, (chosen.quantity - chosen.returned) / 2) + 1);
		String reason = new String[] {"운송 중 파손", "오배송", "유통기한 임박", "수량 초과 납품"}[random.nextInt(4)];
		UUID returnId = uuid();
		String returnNo = next("RT", at);
		UUID key = uuid();
		returns.row(returnId, context.tenantId(), returnNo, order.id, shipment.id, reason, key,
				Idempotency.hash(List.of("RETURN:" + reason, shipment.id.toString(), chosen.id + "=" + quantity)), context.warehouse(), REQUEST_ID, at);
		Line line = chosen.line;
		move(at, line.item, order.warehouse, "RETURN", quantity, reason, "SALES_RETURN", returnNo, Idempotency.derive(key, chosen.id),
				context.warehouse());
		returnLines.row(context.tenantId(), returnId, shipment.id, chosen.id, quantity);
		chosen.returned += quantity;

		// Units that were never invoiced need no credit; the rest is credited, newest invoice first.
		long neverInvoiced = line.shipped - line.invoiced - (line.returned - line.credited);
		long credit = quantity - Math.max(neverInvoiced, 0);
		if (credit > 0) {
			Map<UUID, Invoice> touched = new TreeMap<>();
			Map<UUID, List<Object[]>> perInvoice = new HashMap<>();
			long remaining = credit;
			List<Invoice> newestFirst = new ArrayList<>(order.invoices);
			newestFirst.sort(Comparator.comparing((Invoice invoice) -> invoice.createdAt).thenComparing(invoice -> invoice.id).reversed());
			for (Invoice invoice : newestFirst) {
				for (InvoiceLine invoiceLine : invoice.lines) {
					long take = invoiceLine.line == line ? Math.min(remaining, invoiceLine.quantity - invoiceLine.credited) : 0;
					if (take > 0) {
						remaining -= take;
						touched.put(invoice.id, invoice);
						perInvoice.computeIfAbsent(invoice.id, id -> new ArrayList<>()).add(new Object[] {invoiceLine, take});
					}
				}
			}
			if (remaining != 0) {
				throw new IllegalStateException("Order " + order.orderNo + " counts more invoiced units than its invoices hold");
			}
			for (Invoice invoice : touched.values()) {
				credit(invoice, "RETURN", returnId, reason + " (" + returnNo + ")", perInvoice.get(invoice.id), at, context.warehouse());
			}
		}
		line.returned += quantity;
		line.credited += Math.max(credit, 0);
		touch(order, at);
		audit(at, context.warehouse(), "ORDER_RETURNED", "SALES_ORDER", order.id, map("status", order.status), map("status", order.status,
				"documentNo", returnNo, "reason", reason, "lines", List.of(map("sku", line.item.sku, "quantity", quantity))));
	}

	// --- Invoices and credit notes ------------------------------------------------------------

	private Entry post(Instant at, String description, String sourceType, String sourceId, UUID actor, EntryLine... lines) {
		List<EntryLine> kept = new ArrayList<>();
		long debit = 0;
		long credit = 0;
		for (EntryLine line : lines) {
			if (line.debit() != 0 || line.credit() != 0) {
				kept.add(line);
				debit += line.debit();
				credit += line.credit();
			}
		}
		if (kept.size() < 2 || debit != credit) {
			throw new IllegalStateException("Unbalanced entry for " + sourceType + " " + sourceId + ": " + debit + " / " + credit);
		}
		Entry entry = new Entry();
		entry.index = entries.size();
		entry.date = date(at);
		entry.description = description;
		entry.sourceType = sourceType;
		entry.sourceId = sourceId;
		entry.createdBy = actor;
		entry.createdAt = at;
		entry.lines = kept;
		entries.add(entry);
		return entry;
	}

	private static EntryLine debit(String account, long amount) {
		return new EntryLine(account, amount, 0);
	}

	private static EntryLine credit(String account, long amount) {
		return new EntryLine(account, 0, amount);
	}

	private static long share(long amount, long part, long whole) {
		return whole == 0 ? 0 : BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(part))
				.divide(BigDecimal.valueOf(whole), 0, RoundingMode.HALF_UP).longValueExact();
	}

	private void invoice(Order order, Instant at, boolean first) {
		if (!Set.of("PARTIALLY_SHIPPED", "SHIPPED", "CLOSED").contains(order.status)) {
			return;
		}
		Invoice invoice = new Invoice();
		for (Line line : order.lines) {
			long quantity = line.shipped - line.invoiced - (line.returned - line.credited);
			if (quantity > 0) {
				InvoiceLine invoiceLine = new InvoiceLine();
				invoiceLine.id = uuid();
				invoiceLine.line = line;
				invoiceLine.quantity = quantity;
				invoice.lines.add(invoiceLine);
				invoice.subtotal += quantity * line.item.price;
			}
		}
		if (invoice.subtotal == 0) {
			return;
		}
		long standingSubtotal = 0;
		long standingTax = 0;
		for (Invoice earlier : order.invoices) {
			standingSubtotal += earlier.subtotal - earlier.voidSubtotal;
			standingTax += earlier.tax - earlier.voidTax;
		}
		invoice.tax = Math.max(0, share(order.tax, standingSubtotal + invoice.subtotal, order.subtotal) - standingTax);
		invoice.total = invoice.subtotal + invoice.tax;
		invoice.id = uuid();
		invoice.order = order;
		invoice.invoiceNo = next("IV", at);
		invoice.date = date(at);
		invoice.due = invoice.date.plusDays(order.customer.terms);
		invoice.key = uuid();
		invoice.hash = Idempotency.hash(List.of("INVOICE", order.id.toString(), "null"));
		invoice.createdAt = at;
		for (InvoiceLine invoiceLine : invoice.lines) {
			invoiceLine.line.invoiced += invoiceLine.quantity;
		}
		invoices.add(invoice);
		order.invoices.add(invoice);
		order.customer.invoices.add(invoice);
		post(at, "Invoice " + invoice.invoiceNo + " for " + order.orderNo, "INVOICE", invoice.invoiceNo, context.accounting(),
				debit("1200", invoice.total), credit("4100", invoice.subtotal), credit("2100", invoice.tax));
		audit(at, context.accounting(), "INVOICE_POSTED", "INVOICE", invoice.id, null, map("status", "OPEN", "documentNo", invoice.invoiceNo,
				"invoiceDate", invoice.date.toString(), "subtotal", invoice.subtotal, "tax", invoice.tax, "total", invoice.total));
		audit(at, context.accounting(), "ORDER_INVOICED", "SALES_ORDER", order.id, map("status", order.status),
				map("status", order.status, "documentNo", invoice.invoiceNo, "total", invoice.total));

		if (first && chance(0.015)) {
			Instant voidAt = later(at, 24, 240);
			schedule(voidAt, () -> voidInvoice(invoice, voidAt));
			if (chance(0.7)) {
				Instant againAt = later(voidAt, 24, 48);
				schedule(againAt, () -> invoice(order, againAt, false));
			}
			return;
		}
		planPayment(invoice, at);
	}

	private void voidInvoice(Invoice invoice, Instant at) {
		if (invoice.credited == invoice.total) {
			return;
		}
		List<Object[]> lines = new ArrayList<>();
		for (InvoiceLine line : invoice.lines) {
			if (line.quantity > line.credited) {
				long quantity = line.quantity - line.credited;
				lines.add(new Object[] {line, quantity});
				line.line.invoiced -= quantity;
			}
		}
		credit(invoice, "VOID", null, "단가 오류로 재발행", lines, at, context.accounting());
	}

	/** One credit note against one invoice. {@code lines} holds pairs of invoice line and quantity. */
	private void credit(Invoice invoice, String kind, UUID returnId, String reason, List<Object[]> lines, Instant at, UUID actor) {
		long subtotal = 0;
		for (Object[] pair : lines) {
			InvoiceLine line = (InvoiceLine) pair[0];
			line.credited += (long) pair[1];
			subtotal += (long) pair[1] * line.line.item.price;
		}
		long tax = Math.max(0, share(invoice.tax, invoice.creditedSubtotal + subtotal, invoice.subtotal) - invoice.creditedTax);
		long total = subtotal + tax;
		if (total == 0) {
			return;
		}
		long creditedBefore = invoice.credited;
		long paidBefore = invoice.paid;
		long surplus = Math.max(0, total - invoice.open());
		if (surplus > 0) {
			release(invoice, surplus, at, actor);
		}
		invoice.paid -= surplus;
		invoice.credited += total;
		invoice.creditedSubtotal += subtotal;
		invoice.creditedTax += tax;
		if (kind.equals("VOID")) {
			invoice.voidSubtotal += subtotal;
			invoice.voidTax += tax;
		}
		UUID id = uuid();
		String creditNo = next("CN", at);
		creditNotes.row(id, context.tenantId(), creditNo, invoice.id, kind, returnId, reason, date(at), subtotal, tax, total, actor, REQUEST_ID, at);
		for (Object[] pair : lines) {
			InvoiceLine line = (InvoiceLine) pair[0];
			creditNoteLines.row(context.tenantId(), id, invoice.id, line.id, pair[1], (long) pair[1] * line.line.item.price);
		}
		post(at, "Credit note " + creditNo + " for " + invoice.invoiceNo, "CREDIT_NOTE", creditNo, actor, debit("4190", subtotal),
				debit("2100", tax), credit("1200", total));
		audit(at, actor, kind.equals("VOID") ? "INVOICE_VOIDED" : "INVOICE_CREDITED", "INVOICE", invoice.id,
				map("credited", creditedBefore, "paid", paidBefore), map("documentNo", creditNo, "kind", kind, "reason", reason, "total", total,
						"releasedToCustomerCredit", surplus, "credited", creditedBefore + total));
	}

	/** Money applied beyond what a credited invoice still owes goes back to its receipts, newest application first. */
	private void release(Invoice invoice, long amount, Instant at, UUID actor) {
		List<Receipt> newestFirst = new ArrayList<>();
		invoice.applied.forEach((receipt, net) -> {
			if (net > 0) {
				newestFirst.add(receipt);
			}
		});
		newestFirst.sort(Comparator.comparing((Receipt receipt) -> invoice.touched.get(receipt)).reversed().thenComparing(receipt -> receipt.id));
		long remaining = amount;
		for (Receipt receipt : newestFirst) {
			if (remaining == 0) {
				break;
			}
			long take = Math.min(remaining, invoice.applied.get(receipt));
			String before = receipt.status();
			apply(receipt, invoice, -take, "INVOICE_CREDITED", null, null, actor, at);
			receipt.version++;
			receipt.entries.add(post(at, "Receipt " + receipt.receiptNo + " released from " + invoice.invoiceNo, "RECEIPT", receipt.receiptNo,
					actor, debit("1200", take), credit("2200", take)));
			audit(at, actor, "RECEIPT_RELEASED", "RECEIPT", receipt.id, map("status", before),
					map("status", receipt.status(), "invoiceNo", invoice.invoiceNo, "amount", take));
			remaining -= take;
		}
		if (remaining != 0) {
			throw new IllegalStateException("Invoice " + invoice.invoiceNo + " shows more paid than its applications explain");
		}
	}

	// --- Receipts -----------------------------------------------------------------------------

	/** The application row and the receipt's side of it. The caller changes the invoice's paid amount. */
	private void apply(Receipt receipt, Invoice invoice, long amount, String reason, UUID key, String hash, UUID actor, Instant at) {
		applications.row(context.tenantId(), receipt.id, invoice.id, amount, reason, key, hash, actor, REQUEST_ID, at);
		receipt.applied += amount;
		receipt.net.merge(invoice, amount, Long::sum);
		invoice.applied.merge(receipt, amount, Long::sum);
		invoice.touched.put(receipt, at);
	}

	private void planPayment(Invoice invoice, Instant at) {
		Customer customer = invoice.order.customer;
		double lateDays = switch (customer.profile) {
			case 0 -> random.nextDouble(-5, 3);
			case 1 -> random.nextDouble(5, 45);
			default -> random.nextDouble(30, 120);
		};
		if (customer.profile == 2 && chance(0.25)) {
			return;
		}
		Instant due = invoice.due.atTime(11, 0).atZone(ZONE).toInstant();
		Instant target = due.plusSeconds((long) (lateDays * 86_400));
		Instant payAt = businessTime(target.isAfter(at.plusSeconds(7_200)) ? target : at.plusSeconds(7_200));
		double form = random.nextDouble();
		if (form < 0.82) {
			schedule(payAt, () -> deposit(invoice, payAt, null, true));
		} else if (form < 0.90) {
			long part = Math.max(1, invoice.total * random.nextInt(30, 71) / 100 / 1_000 * 1_000);
			schedule(payAt, () -> deposit(invoice, payAt, part, true));
			Instant restAt = later(payAt, 168, 720);
			schedule(restAt, () -> deposit(invoice, restAt, null, true));
		} else if (form < 0.95) {
			// The payer forgot the invoice number, so somebody has to match the deposit by hand.
			schedule(payAt, () -> deposit(invoice, payAt, null, false));
		} else if (form < 0.97) {
			long extra = 1_000L * random.nextInt(1, 51);
			schedule(payAt, () -> deposit(invoice, payAt, invoice.total + extra, true));
		} else if (form < 0.985) {
			schedule(payAt, () -> {
				Receipt receipt = deposit(invoice, payAt, null, true);
				if (receipt != null) {
					Instant reverseAt = later(payAt, 24, 72);
					schedule(reverseAt, () -> reverse(receipt, reverseAt));
					Instant againAt = later(reverseAt, 120, 480);
					schedule(againAt, () -> deposit(invoice, againAt, null, true));
				}
			});
		} else {
			schedule(payAt, () -> deposit(invoice, payAt, null, true));
		}
	}

	/** One bank notification booked as one receipt, the way the worker books it. */
	private Receipt deposit(Invoice invoice, Instant at, Long planned, boolean named) {
		long open = invoice.open();
		if (open <= 0) {
			return null;
		}
		Customer customer = invoice.order.customer;
		long amount = planned == null ? open : planned;
		String memo = named ? invoice.invoiceNo : "물품대금";
		Receipt receipt = new Receipt();
		receipt.id = uuid();
		receipt.date = date(at);
		receipt.amount = amount;
		receipt.payer = customer.name;
		receipt.memo = memo;
		receipt.createdAt = at;
		receipt.bankEvent = bankEvents.size();
		String eventId = "MB-" + uuid();
		bankEvents.add(new BankEvent(eventId, "{\"eventId\":\"" + eventId + "\",\"accountNo\":\"" + context.bankAccountNo() + "\",\"amount\":"
				+ amount + ",\"currency\":\"" + context.currency() + "\",\"valueDate\":\"" + receipt.date + "\",\"payerName\":\"" + customer.name
				+ "\",\"memo\":\"" + memo + "\"}", at));
		receipt.receiptNo = next("RC", at);
		receipts.add(receipt);
		long take = named ? Math.min(amount, open) : 0;
		List<Map<String, Object>> appliedTo = new ArrayList<>();
		if (take > 0) {
			receipt.customer = customer;
			apply(receipt, invoice, take, "AUTO_MATCH", null, null, SystemActor.ID, at);
			invoice.paid += take;
			appliedTo.add(map("invoiceNo", invoice.invoiceNo, "amount", take));
		}
		receipt.entries.add(post(at, "Deposit " + receipt.receiptNo, "RECEIPT", receipt.receiptNo, SystemActor.ID, debit("1100", amount),
				credit("1200", take), credit("2200", amount - take)));
		audits.add(new Audit(at, SystemActor.ID, "RECEIPT_POSTED", "RECEIPT", receipt.id.toString(), null, map("status", receipt.status(),
				"documentNo", receipt.receiptNo, "amount", amount, "applied", appliedTo, "unapplied", amount - take, "source", BANK_SOURCE,
				"externalId", eventId, "bankEventId", null, "paymentAttemptId", null), receipt.bankEvent));
		if (!named) {
			Instant matchAt = later(at, 2, 48);
			schedule(matchAt, () -> match(receipt, invoice, matchAt));
		}
		return receipt;
	}

	/** Accounting puts an unmatched deposit on the invoice it was meant for. */
	private void match(Receipt receipt, Invoice invoice, Instant at) {
		long amount = Math.min(receipt.amount - receipt.applied, invoice.open());
		if (amount <= 0 || receipt.reversedAt != null) {
			return;
		}
		String before = receipt.status();
		apply(receipt, invoice, amount, "MANUAL", uuid(),
				Idempotency.hash(List.of("APPLY", receipt.id.toString(), invoice.id.toString(), String.valueOf(amount))), context.accounting(), at);
		invoice.paid += amount;
		receipt.customer = invoice.order.customer;
		receipt.version++;
		receipt.entries.add(post(at, "Receipt " + receipt.receiptNo + " applied to " + invoice.invoiceNo, "RECEIPT", receipt.receiptNo,
				context.accounting(), debit("2200", amount), credit("1200", amount)));
		audit(at, context.accounting(), "RECEIPT_APPLIED", "RECEIPT", receipt.id, map("status", before),
				map("status", receipt.status(), "invoiceNo", invoice.invoiceNo, "amount", amount));
	}

	/** The deposit did not hold: everything the receipt did is taken back by mirror entries. */
	private void reverse(Receipt receipt, Instant at) {
		if (receipt.reversedAt != null) {
			return;
		}
		String before = receipt.status();
		String reason = "은행 입금 취소 통보";
		List<Map<String, Object>> reopened = new ArrayList<>();
		List<Map.Entry<Invoice, Long>> nets = new ArrayList<>(receipt.net.entrySet());
		nets.sort(Comparator.comparing(entry -> entry.getKey().id));
		for (Map.Entry<Invoice, Long> entry : nets) {
			long net = entry.getValue();
			if (net != 0) {
				apply(receipt, entry.getKey(), -net, "RECEIPT_REVERSED", null, null, context.accounting(), at);
				entry.getKey().paid -= net;
				reopened.add(map("invoiceNo", entry.getKey().invoiceNo, "amount", net));
			}
		}
		receipt.applied = 0;
		receipt.reversedAt = at;
		receipt.reversalReason = reason;
		receipt.version++;
		int mirrored = 0;
		for (Entry original : new ArrayList<>(receipt.entries)) {
			if (original.reverses == null && !original.reversed) {
				Entry mirror = post(at, "Reversal of receipt " + receipt.receiptNo, "RECEIPT", receipt.receiptNo, context.accounting(),
						original.lines.stream().map(line -> new EntryLine(line.account(), line.credit(), line.debit())).toArray(EntryLine[]::new));
				mirror.reverses = original;
				original.reversed = true;
				receipt.entries.add(mirror);
				mirrored++;
			}
		}
		audit(at, context.accounting(), "RECEIPT_REVERSED", "RECEIPT", receipt.id, map("status", before),
				map("status", "REVERSED", "reason", reason, "reopened", reopened, "entriesReversed", mirrored));
	}

	// --- Helpers ------------------------------------------------------------------------------

	static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Rows of one table in PostgreSQL's COPY text format. */
	static final class Tab {
		final StringBuilder text = new StringBuilder();
		int rows;

		void row(Object... values) {
			for (int i = 0; i < values.length; i++) {
				if (i > 0) {
					text.append('\t');
				}
				Object value = values[i];
				if (value == null) {
					text.append("\\N");
				} else if (value instanceof String string) {
					for (int c = 0; c < string.length(); c++) {
						char ch = string.charAt(c);
						switch (ch) {
							case '\\' -> text.append("\\\\");
							case '\t' -> text.append("\\t");
							case '\n' -> text.append("\\n");
							case '\r' -> text.append("\\r");
							default -> text.append(ch);
						}
					}
				} else if (value instanceof Boolean flag) {
					text.append(flag ? 't' : 'f');
				} else {
					text.append(value);
				}
			}
			text.append('\n');
			rows++;
		}
	}
}
