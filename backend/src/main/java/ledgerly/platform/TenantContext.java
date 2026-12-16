package ledgerly.platform;

import java.util.UUID;

/**
 * Who the current thread is acting as. Read by {@link TenantTransactionManager} at the start of
 * every transaction and handed to PostgreSQL, where row-level security policies enforce it.
 */
public final class TenantContext {
	public record Scope(UUID tenantId, UUID userId) {}

	private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

	private TenantContext() {}

	public static void set(UUID tenantId, UUID userId) {
		CURRENT.set(new Scope(tenantId, userId));
	}

	public static Scope current() {
		return CURRENT.get();
	}

	public static Scope required() {
		Scope scope = CURRENT.get();
		if (scope == null || scope.tenantId() == null || scope.userId() == null) {
			throw new IllegalStateException("No tenant scope on this thread");
		}
		return scope;
	}

	public static void clear() {
		CURRENT.remove();
	}
}
