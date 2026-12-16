package ledgerly.identity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@PreAuthorize("hasAuthority('" + Permission.MEMBERS_MANAGE + "')")
class MemberController {
	record RoleChange(@NotNull Role role) {}

	private final IdentityService identity;

	MemberController(IdentityService identity) {
		this.identity = identity;
	}

	@GetMapping("/api/members")
	List<IdentityService.MemberView> members() {
		return identity.members();
	}

	@PatchMapping("/api/members/{userId}/role")
	IdentityService.MemberView changeRole(@PathVariable UUID userId, @Valid @RequestBody RoleChange body) {
		return identity.changeRole(userId, body.role());
	}
}
