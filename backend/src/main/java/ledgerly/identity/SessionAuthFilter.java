package ledgerly.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ledgerly.platform.TenantContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Turns the session's (user, tenant) pair into the request's identity and tenant scope. The role is
 * not trusted from the session: it is read from the database each time.
 */
public class SessionAuthFilter extends OncePerRequestFilter {
	public static final String USER_ID = "ledgerly.userId";
	public static final String TENANT_ID = "ledgerly.tenantId";

	private final IdentityService identity;

	public SessionAuthFilter(IdentityService identity) {
		this.identity = identity;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		try {
			HttpSession session = request.getSession(false);
			if (session != null && session.getAttribute(USER_ID) instanceof String userId
					&& session.getAttribute(TENANT_ID) instanceof String tenantId) {
				Optional<CurrentUser> user = identity.resolve(UUID.fromString(userId), UUID.fromString(tenantId));
				if (user.isPresent()) {
					List<SimpleGrantedAuthority> authorities = new ArrayList<>();
					authorities.add(new SimpleGrantedAuthority("ROLE_" + user.get().role().name()));
					user.get().role().permissions().forEach(p -> authorities.add(new SimpleGrantedAuthority(p)));
					SecurityContextHolder.getContext()
							.setAuthentication(new UsernamePasswordAuthenticationToken(user.get(), null, authorities));
					TenantContext.set(user.get().tenantId(), user.get().userId());
				} else {
					session.invalidate();
				}
			}
			chain.doFilter(request, response);
		} finally {
			// The security context itself is cleared by Spring Security's own filter further out.
			TenantContext.clear();
		}
	}
}
