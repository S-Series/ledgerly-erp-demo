package ledgerly.catalog;

import jakarta.validation.Valid;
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
class WarehouseController {
	record CreateRequest(@NotNull @Pattern(regexp = CatalogRules.CODE) String code, @NotBlank @Size(max = 100) String name) {}

	record UpdateRequest(@NotBlank @Size(max = 100) String name, @NotNull Integer version) {}

	private final WarehouseService warehouses;

	WarehouseController(WarehouseService warehouses) {
		this.warehouses = warehouses;
	}

	@GetMapping("/api/warehouses")
	Page<WarehouseService.Warehouse> list(@RequestParam(required = false) String q, @RequestParam(required = false) String after,
			@RequestParam(defaultValue = "50") int limit) {
		return warehouses.list(q, after, Page.clamp(limit));
	}

	@GetMapping("/api/warehouses/{id}")
	WarehouseService.Warehouse get(@PathVariable UUID id) {
		return warehouses.get(id);
	}

	@PostMapping("/api/warehouses")
	@ResponseStatus(HttpStatus.CREATED)
	@PreAuthorize("hasAuthority('" + Permission.CATALOG_MANAGE + "')")
	WarehouseService.Warehouse create(@Valid @RequestBody CreateRequest body) {
		return warehouses.create(new WarehouseService.NewWarehouse(body.code(), body.name().strip()));
	}

	@PutMapping("/api/warehouses/{id}")
	@PreAuthorize("hasAuthority('" + Permission.CATALOG_MANAGE + "')")
	WarehouseService.Warehouse update(@PathVariable UUID id, @Valid @RequestBody UpdateRequest body) {
		return warehouses.update(id, new WarehouseService.WarehouseChange(body.name().strip(), body.version()));
	}
}
