package ledgerly.audit;

import java.util.List;
import ledgerly.identity.Permission;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuditController {
	private final AuditLog auditLog;

	AuditController(AuditLog auditLog) {
		this.auditLog = auditLog;
	}

	@GetMapping("/api/audit")
	@PreAuthorize("hasAuthority('" + Permission.AUDIT_READ + "')")
	List<AuditLog.Entry> recent(@RequestParam(required = false) Long before,
			@RequestParam(defaultValue = "50") int limit) {
		return auditLog.recent(before, Math.max(1, Math.min(limit, 200)));
	}
}
