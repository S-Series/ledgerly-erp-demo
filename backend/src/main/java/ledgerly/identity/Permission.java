package ledgerly.identity;

/** Permission names used in {@code @PreAuthorize}. Roles are bundles of these. */
public final class Permission {
	public static final String TENANT_MANAGE = "tenant:manage";
	public static final String MEMBERS_MANAGE = "members:manage";
	public static final String AUDIT_READ = "audit:read";
	/** Create and edit customers, items and warehouses. Reading them needs no permission. */
	public static final String CATALOG_MANAGE = "catalog:manage";
	/** Record stock receipts and adjustments. */
	public static final String INVENTORY_ADJUST = "inventory:adjust";

	/** Create, edit, submit, cancel and close sales orders. Reading them needs no permission. */
	public static final String SALES_ORDER = "sales:order";
	/** Approve or reject an order that waits for approval. Never the order's own author. */
	public static final String SALES_APPROVE = "sales:approve";
	/** Post shipments and returns. */
	public static final String INVENTORY_SHIP = "inventory:ship";

	/** Post invoices for shipped goods and void them. Credit notes for returns follow the return itself. */
	public static final String BILLING_INVOICE = "billing:invoice";
	/** Apply receipts to invoices and reverse a receipt. */
	public static final String PAYMENTS_MATCH = "payments:match";
	/** Read the journal, the trial balance, the reconciliation and the bank notifications. */
	public static final String LEDGER_READ = "ledger:read";
	/** Close a fiscal period. */
	public static final String LEDGER_CLOSE = "ledger:close";

	private Permission() {}
}
