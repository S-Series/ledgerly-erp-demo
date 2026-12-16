package ledgerly.identity;

import java.util.Set;

public enum Role {
	ADMIN(Set.of(Permission.TENANT_MANAGE, Permission.MEMBERS_MANAGE, Permission.AUDIT_READ,
			Permission.CATALOG_MANAGE, Permission.INVENTORY_ADJUST, Permission.SALES_ORDER, Permission.SALES_APPROVE,
			Permission.INVENTORY_SHIP, Permission.BILLING_INVOICE, Permission.PAYMENTS_MATCH, Permission.LEDGER_READ,
			Permission.LEDGER_CLOSE)),
	SALES(Set.of(Permission.CATALOG_MANAGE, Permission.SALES_ORDER)),
	WAREHOUSE(Set.of(Permission.INVENTORY_ADJUST, Permission.INVENTORY_SHIP)),
	ACCOUNTING(Set.of(Permission.AUDIT_READ, Permission.SALES_APPROVE, Permission.BILLING_INVOICE, Permission.PAYMENTS_MATCH,
			Permission.LEDGER_READ, Permission.LEDGER_CLOSE));

	private final Set<String> permissions;

	Role(Set<String> permissions) {
		this.permissions = permissions;
	}

	public Set<String> permissions() {
		return permissions;
	}
}
