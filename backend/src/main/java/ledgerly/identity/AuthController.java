package ledgerly.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuthController {
	record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 200) String password,
			@Size(max = 40) String tenantSlug) {}

	record Me(UUID userId, UUID tenantId, String email, String displayName, Role role, Set<String> permissions) {
		static Me of(CurrentUser user) {
			return new Me(user.userId(), user.tenantId(), user.email(), user.displayName(), user.role(),
					user.role().permissions());
		}
	}

	private final IdentityService identity;

	AuthController(IdentityService identity) {
		this.identity = identity;
	}

	@PostMapping("/api/auth/login")
	Me login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
		CurrentUser user = identity.login(body.email(), body.password(), body.tenantSlug());
		HttpSession existing = request.getSession(false);
		if (existing != null) {
			existing.invalidate(); // never reuse a pre-login session id
		}
		HttpSession session = request.getSession(true);
		session.setAttribute(SessionAuthFilter.USER_ID, user.userId().toString());
		session.setAttribute(SessionAuthFilter.TENANT_ID, user.tenantId().toString());
		return Me.of(user);
	}

	@PostMapping("/api/auth/logout")
	ResponseEntity<Void> logout(HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session != null) {
			session.invalidate();
		}
		return ResponseEntity.noContent().build();
	}

	@GetMapping("/api/auth/me")
	Me me(@AuthenticationPrincipal CurrentUser user) {
		return Me.of(user);
	}
}
