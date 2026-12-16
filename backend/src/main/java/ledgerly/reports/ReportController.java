package ledgerly.reports;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;
import ledgerly.identity.Permission;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Who reads which report follows the roles that already own the underlying data: receivables
 * with {@code ledger:read}; stock and its cost with {@code inventory:adjust} or
 * {@code ledger:read} (sales does not see cost); sales by month with {@code sales:order} or
 * {@code ledger:read}.
 */
@RestController
class ReportController {
	private static final String BOOKS = "hasAuthority('" + Permission.LEDGER_READ + "')";
	private static final String STOCK = "hasAnyAuthority('" + Permission.INVENTORY_ADJUST + "', '" + Permission.LEDGER_READ + "')";
	private static final String SALES = "hasAnyAuthority('" + Permission.SALES_ORDER + "', '" + Permission.LEDGER_READ + "')";

	private final ReportService reports;

	ReportController(ReportService reports) {
		this.reports = reports;
	}

	@GetMapping("/api/reports/ar-aging")
	@PreAuthorize(BOOKS)
	ReportService.Aging arAging(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
		return reports.arAging(asOf);
	}

	@GetMapping("/api/reports/stock")
	@PreAuthorize(STOCK)
	ReportService.Stock stock(@RequestParam(required = false) UUID warehouseId) {
		return reports.stock(warehouseId);
	}

	@GetMapping("/api/reports/monthly-sales")
	@PreAuthorize(SALES)
	ReportService.MonthlySales monthlySales(@RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM") YearMonth from,
			@RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM") YearMonth to) {
		return reports.monthlySales(from, to);
	}
}