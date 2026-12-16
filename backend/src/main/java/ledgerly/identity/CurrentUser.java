package ledgerly.identity;

import java.util.UUID;

/** The authenticated caller, re-read from the database on every request. */
public record CurrentUser(UUID userId, UUID tenantId, String email, String displayName, Role role) {}
