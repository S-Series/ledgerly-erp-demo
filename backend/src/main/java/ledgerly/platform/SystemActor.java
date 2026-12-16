package ledgerly.platform;

import java.util.UUID;

/**
 * The user under which the application records work that no person started, such as booking a
 * bank notification. It is a real row in {@code app_users} (created by the V4 migration) without
 * a membership or a usable password, so every "who did this" column and every audit row keeps its
 * ordinary shape and its foreign key, and nobody can sign in as it. No tenant can read the row,
 * so a query that lists who wrote something names this user itself.
 */
public final class SystemActor {
	public static final UUID ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
	public static final String NAME = "시스템";

	private SystemActor() {}
}
