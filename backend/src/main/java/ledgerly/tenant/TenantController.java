package ledgerly.tenant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import ledgerly.identity.Permission;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TenantController {
	record SettingsRequest(@NotBlank @Size(max = 100) String name, @NotNull @Min(0) @Max(10000) Integer taxRateBps,
			@NotNull @Min(0) Long orderApprovalLimit, @NotNull @Pattern(regexp = "^[A-Z0-9]{0,6}$") String documentPrefix,
			@NotNull Integer version) {}

	private final TenantService tenants;

	TenantController(TenantService tenants) {
		this.tenants = tenants;
	}

	@GetMapping("/api/tenant")
	TenantService.Tenant current() {
		return tenants.current();
	}

	@PutMapping("/api/tenant/settings")
	@PreAuthorize("hasAuthority('" + Permission.TENANT_MANAGE + "')")
	TenantService.Tenant update(@Valid @RequestBody SettingsRequest body) {
		return tenants.updateSettings(new TenantService.SettingsChange(body.name().strip(), body.taxRateBps(),
				body.orderApprovalLimit(), body.documentPrefix(), body.version()));
	}
}
