package ledgerly.identity;

import java.util.Set;

public enum Role {
	ADMIN(Set.of(Permission.TENANT_MANAGE, Permission.MEMBERS_MANAGE, Permission.AUDIT_READ,
			Permission.CATALOG_MANAGE, Permission.INVENTORY_ADJUST)),
	SALES(Set.of(Permission.CATALOG_MANAGE)),
	WAREHOUSE(Set.of(Permission.INVENTORY_ADJUST)),
	ACCOUNTING(Set.of(Permission.AUDIT_READ));

	private final Set<String> permissions;

	Role(Set<String> permissions) {
		this.permissions = permissions;
	}

	public Set<String> permissions() {
		return permissions;
	}
}
