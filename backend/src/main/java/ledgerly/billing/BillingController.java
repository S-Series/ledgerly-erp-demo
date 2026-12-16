package ledgerly.billing;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.UUID;
import ledgerly.identity.Permission;
import ledgerly.platform.Idempotency;
import ledgerly.platform.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Invoices and receipts. Reading is open to every member of the tenant (sales needs to see what a
 * customer owes). Posting and voiding invoices needs {@code billing:invoice}; applying and
 * reversing receipts needs {@code payments:match}.
 */
@RestController
class BillingController {
	private static final String INVOICE = "hasAuthority('" + Permission.BILLING_INVOICE + "')";
	private static final String MATCH = "hasAuthority('" + Permission.PAYMENTS_MATCH + "')";

	record InvoiceRequest(LocalDate invoiceDate) {}

	record ReasonRequest(@NotBlank @Size(max = 200) String reason) {}

	record ApplicationRequest(@NotNull UUID invoiceId, @NotNull @Min(1) @Max(10_000_000_000_000L) Long amount) {}

	private final InvoiceService invoices;
	private final ReceiptService receipts;

	BillingController(InvoiceService invoices, ReceiptService receipts) {
		this.invoices = invoices;
		this.receipts = receipts;
	}

	/** 201 when the invoice was posted, 200 when the key was a repeat and the original is returned. */
	@PostMapping("/api/orders/{id}/invoices")
	@PreAuthorize(INVOICE)
	ResponseEntity<InvoiceService.Invoice> create(@PathVariable UUID id,
			@RequestHeader(value = Idempotency.HEADER, required = false) String key,
			@RequestBody(required = false) InvoiceRequest body) {
		InvoiceService.Posted posted = invoices.create(id, body == null ? null : body.invoiceDate(), Idempotency.parse(key));
		// Read back after the posting transaction has ended, so the number series is not held for the read.
		return ResponseEntity.status(posted.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(invoices.get(posted.invoiceId()));
	}

	@GetMapping("/api/invoices")
	Page<InvoiceService.InvoiceSummary> list(@RequestParam(required = false) String status,
			@RequestParam(required = false) UUID orderId, @RequestParam(required = false) UUID customerId,
			@RequestParam(defaultValue = "false") boolean open, @RequestParam(required = false) String after,
			@RequestParam(defaultValue = "50") int limit) {
		return invoices.list(blankToNull(status), orderId, customerId, open, after, Page.clamp(limit));
	}

	@GetMapping("/api/invoices/{id}")
	InvoiceService.Invoice get(@PathVariable UUID id) {
		return invoices.get(id);
	}

	@PostMapping("/api/invoices/{id}/void")
	@PreAuthorize(INVOICE)
	InvoiceService.Invoice voidInvoice(@PathVariable UUID id, @Valid @RequestBody ReasonRequest body) {
		return invoices.get(invoices.voidInvoice(id, body.reason().strip()));
	}

	@GetMapping("/api/receipts")
	Page<ReceiptService.Receipt> receipts(@RequestParam(required = false) String status,
			@RequestParam(defaultValue = "false") boolean unapplied, @RequestParam(required = false) String after,
			@RequestParam(defaultValue = "50") int limit) {
		return receipts.list(blankToNull(status), unapplied, after, Page.clamp(limit));
	}

	@GetMapping("/api/receipts/{id}")
	ReceiptService.Receipt receipt(@PathVariable UUID id) {
		return receipts.get(id);
	}

	/** 201 when the money was applied, 200 when the key was a repeat. */
	@PostMapping("/api/receipts/{id}/applications")
	@PreAuthorize(MATCH)
	ResponseEntity<ReceiptService.Receipt> apply(@PathVariable UUID id,
			@RequestHeader(value = Idempotency.HEADER, required = false) String key, @Valid @RequestBody ApplicationRequest body) {
		ReceiptService.Posted posted = receipts.apply(id, body.invoiceId(), body.amount(), Idempotency.parse(key));
		return ResponseEntity.status(posted.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(receipts.get(id));
	}

	@PostMapping("/api/receipts/{id}/reverse")
	@PreAuthorize(MATCH)
	ReceiptService.Receipt reverse(@PathVariable UUID id, @Valid @RequestBody ReasonRequest body) {
		return receipts.get(receipts.reverse(id, body.reason().strip()));
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}
}
