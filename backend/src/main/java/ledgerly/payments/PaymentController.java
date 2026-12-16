package ledgerly.payments;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import ledgerly.identity.Permission;
import ledgerly.platform.Idempotency;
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
 * Gateway payments. Starting, confirming and cancelling a payment moves money and needs
 * {@code payments:match}, like matching a deposit by hand; the settlement comparison is ledger
 * reading. Every member of the tenant can see the attempts on an invoice.
 */
@RestController
class PaymentController {
	private static final String PAY = "hasAuthority('" + Permission.PAYMENTS_MATCH + "')";
	private static final String READ = "hasAuthority('" + Permission.LEDGER_READ + "')";

	/** What the browser needs to open the gateway's payment window. Neither key is a secret. */
	record Config(String gateway, boolean enabled, String clientKey) {}

	/**
	 * {@code customerKey} identifies the payer to the gateway's SDK. It is derived from our
	 * customer id and says nothing else about the customer.
	 */
	record Started(PaymentService.Attempt attempt, String clientKey, String customerKey) {}

	record ConfirmRequest(@NotBlank @Size(max = 200) String paymentKey, @NotBlank @Size(max = 64) String orderId,
			@NotNull @Min(1) @Max(10_000_000_000_000L) Long amount) {}

	record CancelRequest(@NotBlank @Size(max = 200) String reason, @Min(1) @Max(10_000_000_000_000L) Long amount) {}

	private final PaymentService payments;
	private final PaymentGateway gateway;

	PaymentController(PaymentService payments, PaymentGateway gateway) {
		this.payments = payments;
		this.gateway = gateway;
	}

	@GetMapping("/api/payments/config")
	Config config() {
		return new Config(gateway.name(), gateway.configured(), gateway.configured() ? gateway.clientKey() : null);
	}

	@PostMapping("/api/invoices/{id}/payment-attempts")
	@PreAuthorize(PAY)
	ResponseEntity<Started> start(@PathVariable UUID id) {
		PaymentService.Attempt attempt = payments.start(id);
		return ResponseEntity.status(HttpStatus.CREATED)
				.body(new Started(attempt, gateway.clientKey(), "customer-" + attempt.customerId()));
	}

	@GetMapping("/api/invoices/{id}/payment-attempts")
	List<PaymentService.Attempt> ofInvoice(@PathVariable UUID id) {
		return payments.ofInvoice(id);
	}

	@GetMapping("/api/payment-attempts/{id}")
	PaymentService.Attempt get(@PathVariable UUID id) {
		return payments.get(id);
	}

	/** Called by the page the gateway sends the customer back to. Repeating it is harmless. */
	@PostMapping("/api/payments/confirm")
	@PreAuthorize(PAY)
	PaymentService.Attempt confirm(@Valid @RequestBody ConfirmRequest body) {
		return payments.confirm(body.orderId().strip(), body.paymentKey().strip(), body.amount());
	}

	/** Returns money through the gateway: all of what is left, or {@code amount} of it. */
	@PostMapping("/api/payment-attempts/{id}/cancel")
	@PreAuthorize(PAY)
	PaymentService.Attempt cancel(@PathVariable UUID id, @RequestHeader(value = Idempotency.HEADER, required = false) String key,
			@Valid @RequestBody CancelRequest body) {
		return payments.cancel(id, body.reason().strip(), body.amount(), Idempotency.parse(key));
	}

	@GetMapping("/api/payments/settlements")
	@PreAuthorize(READ)
	PaymentService.SettlementReport settlements(@RequestParam LocalDate from, @RequestParam LocalDate to) {
		return payments.settlements(from, to);
	}
}