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
class ItemController {
	record CreateRequest(@NotNull @Pattern(regexp = CatalogRules.CODE) String sku, @NotBlank @Size(max = 100) String name,
			@NotBlank @Size(max = 20) String unit, @NotNull @Min(0) @Max(CatalogRules.MAX_AMOUNT) Long unitPrice) {}

	record UpdateRequest(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 20) String unit,
			@NotNull @Min(0) @Max(CatalogRules.MAX_AMOUNT) Long unitPrice,
			@NotNull @Pattern(regexp = CatalogRules.STATUS) String status, @NotNull Integer version) {}

	private final ItemService items;

	ItemController(ItemService items) {
		this.items = items;
	}

	@GetMapping("/api/items")
	Page<ItemService.Item> list(@RequestParam(required = false) String q, @RequestParam(required = false) String after,
			@RequestParam(defaultValue = "50") int limit) {
		return items.list(q, after, Page.clamp(limit));
	}

	@GetMapping("/api/items/{id}")
	ItemService.Item get(@PathVariable UUID id) {
		return items.get(id);
	}

	@PostMapping("/api/items")
	@ResponseStatus(HttpStatus.CREATED)
	@PreAuthorize("hasAuthority('" + Permission.CATALOG_MANAGE + "')")
	ItemService.Item create(@Valid @RequestBody CreateRequest body) {
		return items.create(new ItemService.NewItem(body.sku(), body.name().strip(), body.unit().strip(), body.unitPrice()));
	}

	@PutMapping("/api/items/{id}")
	@PreAuthorize("hasAuthority('" + Permission.CATALOG_MANAGE + "')")
	ItemService.Item update(@PathVariable UUID id, @Valid @RequestBody UpdateRequest body) {
		return items.update(id, new ItemService.ItemChange(body.name().strip(), body.unit().strip(), body.unitPrice(),
				body.status(), body.version()));
	}
}
