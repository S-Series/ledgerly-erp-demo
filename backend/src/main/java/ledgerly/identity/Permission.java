package ledgerly.identity;

/** Permission names used in {@code @PreAuthorize}. Roles are bundles of these. */
public final class Permission {
	public static final String TENANT_MANAGE = "tenant:manage";
	public static final String MEMBERS_MANAGE = "members:manage";
	public static final String AUDIT_READ = "audit:read";

	private Permission() {}
}
