package ledgerly.identity;

import java.util.Set;

public enum Role {
	ADMIN(Set.of(Permission.TENANT_MANAGE, Permission.MEMBERS_MANAGE, Permission.AUDIT_READ)),
	SALES(Set.of()),
	WAREHOUSE(Set.of()),
	ACCOUNTING(Set.of(Permission.AUDIT_READ));

	private final Set<String> permissions;

	Role(Set<String> permissions) {
		this.permissions = permissions;
	}

	public Set<String> permissions() {
		return permissions;
	}
}
