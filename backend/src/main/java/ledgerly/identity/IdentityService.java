package ledgerly.identity;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import ledgerly.audit.AuditLog;
import ledgerly.platform.ApiException;
import ledgerly.platform.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class IdentityService {
	public record MemberView(UUID userId, String email, String displayName, Role role) {}

	private final IdentityRepository repository;
	private final PasswordEncoder passwordEncoder;
	private final TransactionTemplate transactions;
	private final AuditLog auditLog;
	private final String dummyHash;

	IdentityService(IdentityRepository repository, PasswordEncoder passwordEncoder, TransactionTemplate transactions,
			AuditLog auditLog) {
		this.repository = repository;
		this.passwordEncoder = passwordEncoder;
		this.transactions = transactions;
		this.auditLog = auditLog;
		// Verified against when the email is unknown, so both failures cost the same time.
		this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
	}

	/**
	 * Checks the password, then resolves which tenant the session belongs to. Runs before any scope
	 * exists; it sets the scope itself, step by step, and always clears it.
	 */
	public CurrentUser login(String email, String password, String tenantSlug) {
		ApiException invalid = new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email or password is incorrect");
		try {
			TenantContext.clear();
			Optional<IdentityRepository.Credentials> credentials =
					transactions.execute(status -> repository.findCredentials(email.strip().toLowerCase()));
			boolean matches = passwordEncoder.matches(password, credentials.map(IdentityRepository.Credentials::passwordHash).orElse(dummyHash));
			if (credentials.isEmpty() || !matches) {
				throw invalid;
			}
			UUID userId = credentials.get().userId();
			TenantContext.set(null, userId);
			List<IdentityRepository.TenantChoice> tenants = transactions.execute(status -> repository.tenantsOf(userId));
			IdentityRepository.TenantChoice chosen;
			if (tenantSlug != null && !tenantSlug.isBlank()) {
				chosen = tenants.stream().filter(t -> t.slug().equals(tenantSlug)).findFirst().orElseThrow(() -> invalid);
			} else if (tenants.size() == 1) {
				chosen = tenants.get(0);
			} else if (tenants.isEmpty()) {
				throw invalid;
			} else {
				throw new ApiException(HttpStatus.CONFLICT, "TENANT_REQUIRED", "This account belongs to several tenants; send tenantSlug");
			}
			return resolve(userId, chosen.tenantId()).orElseThrow(() -> invalid);
		} finally {
			TenantContext.clear();
		}
	}

	/** Re-reads the membership so a removed or re-assigned role takes effect on the next request. */
	public Optional<CurrentUser> resolve(UUID userId, UUID tenantId) {
		TenantContext.Scope previous = TenantContext.current();
		TenantContext.clear(); // the lookup binds (tenantId, userId) itself, together with its query
		try {
			return transactions.execute(status -> repository.findCurrentUser(userId, tenantId));
		} finally {
			if (previous == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(previous.tenantId(), previous.userId());
			}
		}
	}

	@Transactional(readOnly = true)
	public List<MemberView> members() {
		return repository.members(TenantContext.required().tenantId()).stream()
				.map(m -> new MemberView(m.userId(), m.email(), m.displayName(), m.role())).toList();
	}

	@Transactional
	public MemberView changeRole(UUID userId, Role next) {
		UUID tenantId = TenantContext.required().tenantId();
		List<IdentityRepository.Member> members = repository.lockMembers(tenantId);
		IdentityRepository.Member target = members.stream().filter(m -> m.userId().equals(userId)).findFirst()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND", "No such member in this tenant"));
		if (target.role() == next) {
			return new MemberView(target.userId(), target.email(), target.displayName(), target.role());
		}
		long admins = members.stream().filter(m -> m.role() == Role.ADMIN).count();
		if (target.role() == Role.ADMIN && admins <= 1) {
			throw new ApiException(HttpStatus.CONFLICT, "LAST_ADMIN", "A tenant must keep at least one admin");
		}
		if (repository.updateRole(tenantId, userId, target.role(), next) != 1) {
			throw new ApiException(HttpStatus.CONFLICT, "STALE_STATE", "The member changed; reload and retry");
		}
		auditLog.record("MEMBER_ROLE_CHANGED", "MEMBER", userId.toString(),
				Map.of("role", target.role().name()), Map.of("role", next.name()));
		return new MemberView(target.userId(), target.email(), target.displayName(), next);
	}
}
