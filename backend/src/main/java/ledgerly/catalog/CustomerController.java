package ledgerly.catalog;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import ledgerly.identity.Permission;
import ledgerly.platform.Page;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reading is open to every member of the tenant; writing needs {@code catalog:manage}. */
@RestController
class CustomerController {
	record CreateRequest(@NotNull @Pattern(regexp = CatalogRules.CODE) String code, @NotBlank @Size(max = 100) String name,
			@NotNull @Min(0) @Max(CatalogRules.MAX_AMOUNT) Long creditLimit) {}

	record UpdateRequest(@NotBlank @Size(max = 100) String name, @NotNull @Min(0) @Max(CatalogRules.MAX_AMOUNT) Long creditLimit,
			@NotNull @Pattern(regexp = CatalogRules.STATUS) String status, @NotNull Integer version) {}

	private final CustomerService customers;

	CustomerController(CustomerService customers) {
		this.customers = customers;
	}

	@GetMapping("/api/customers")
	Page<CustomerService.Customer> list(@RequestParam(required = false) String q, @RequestParam(required = false) String after,
			@RequestParam(defaultValue = "50") int limit) {
		return customers.list(q, after, Page.clamp(limit));
	}

	@GetMapping("/api/customers/{id}")
	CustomerService.Customer get(@PathVariable UUID id) {
		return customers.get(id);
	}

	@PostMapping("/api/customers")
	@ResponseStatus(HttpStatus.CREATED)
	@PreAuthorize("hasAuthority('" + Permission.CATALOG_MANAGE + "')")
	CustomerService.Customer create(@Valid @RequestBody CreateRequest body) {
		return customers.create(new CustomerService.NewCustomer(body.code(), body.name().strip(), body.creditLimit()));
	}

	@PutMapping("/api/customers/{id}")
	@PreAuthorize("hasAuthority('" + Permission.CATALOG_MANAGE + "')")
	CustomerService.Customer update(@PathVariable UUID id, @Valid @RequestBody UpdateRequest body) {
		return customers.update(id, new CustomerService.CustomerChange(body.name().strip(), body.creditLimit(), body.status(),
				body.version()));
	}
}
