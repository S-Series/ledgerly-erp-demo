package ledgerly.catalog;

/** Input rules shared by the catalog endpoints. The same rules are CHECK constraints in the schema. */
final class CatalogRules {
	/** Customer codes, warehouse codes and SKUs: upper-case letters, digits and hyphens. */
	static final String CODE = "^[A-Z0-9][A-Z0-9-]{0,29}$";
	static final String STATUS = "ACTIVE|INACTIVE";
	/** Upper bound for amounts in minor units; far above any real value, far below bigint overflow. */
	static final long MAX_AMOUNT = 1_000_000_000_000L;

	private CatalogRules() {}
}
