package org.alim.product.catalogue.api;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import org.alim.product.catalogue.application.ProductService;
import org.alim.product.catalogue.application.ProductState;
import org.alim.product.config.OpenApiConfiguration;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;

/**
 * Product catalogue. Reads are public (customers see only sellable products); creating and changing products needs
 * the {@code ADMIN} role. Admins also read through the public endpoints, with their token, and then see every
 * product in every state.
 * <p>
 * Thin by design: maps HTTP to one {@link ProductService} call. Business rules live on the {@code Product}
 * aggregate; errors are mapped in {@link ProductExceptionHandler}.
 */
@RestController
@RequestMapping("/api/v1/products")
@RequiredArgsConstructor
@Tag(name = "Products", description = "Catalogue products and their lifecycle: DRAFT → ACTIVE ⇄ INACTIVE → ARCHIVED")
public class ProductController {

    private static final String ADMIN = "ROLE_ADMIN";

    private final ProductService productService;

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Create a product", description = "Creates the product as a DRAFT, not yet visible to customers.",
            security = @SecurityRequirement(name = OpenApiConfiguration.BEARER))
    @ApiResponse(responseCode = "201", description = "Created; Location points to the new product")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR: the request is malformed")
    @ApiResponse(responseCode = "401", description = "UNAUTHENTICATED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: the ADMIN role is required")
    @ApiResponse(responseCode = "409", description = "SKU_ALREADY_EXISTS: SKUs are never reused")
    @ApiResponse(responseCode = "422", description = "INVALID_SKU, INVALID_PRODUCT, INVALID_PRODUCT_PRICE or "
            + "INVALID_MONEY: a business rule rejected a value (see errors[].field)")
    public ResponseEntity<ProductResponse> create(@Valid @RequestBody CreateProductRequest request) {

        ProductResponse response = ProductResponse.of(productService.create(request.toCommand()));

        return ResponseEntity
                .created(ServletUriComponentsBuilder.fromCurrentRequest()
                        .path("/{id}")
                        .buildAndExpand(response.id())
                        .toUri())
                .body(response);
    }

    @GetMapping
    @Operation(summary = "Browse products",
            description = "Customers and anonymous callers get sellable (ACTIVE) products only. Admins get every "
                    + "product and may filter by status. Ordered by name.")
    @ApiResponse(responseCode = "200", description = "One page of products")
    @ApiResponse(responseCode = "400", description = "Invalid paging or status parameter")
    public PageResponse<ProductResponse> list(
            @Parameter(description = "Admins only: products in this state. Ignored for everyone else.")
            @RequestParam(required = false) ProductState status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @Parameter(hidden = true) Authentication caller
    ) {

        var result = isAdmin(caller)
                ? productService.list(status, page, size)
                : productService.listSellable(page, size);

        return PageResponse.of(result, ProductResponse::of);
    }

    @GetMapping("/{productId}")
    @Operation(summary = "Get a product",
            description = "Customers and anonymous callers only see sellable (ACTIVE) products; admins see all.")
    @ApiResponse(responseCode = "200", description = "The product")
    @ApiResponse(responseCode = "404", description = "PRODUCT_NOT_FOUND, also for products the caller may not see")
    public ProductResponse get(@PathVariable UUID productId, @Parameter(hidden = true) Authentication caller) {

        var result = isAdmin(caller) ? productService.get(productId) : productService.getSellable(productId);

        return ProductResponse.of(result);
    }

    @PatchMapping("/{productId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Update a product or change its lifecycle state",
            description = "Changes the given attributes, then moves the product to the target status if one is "
                    + "given: ACTIVE (activate or reactivate; needs a price), INACTIVE (deactivate) or ARCHIVED "
                    + "(retire; archived products are read-only). One transaction: all or nothing.",
            security = @SecurityRequirement(name = OpenApiConfiguration.BEARER))
    @ApiResponse(responseCode = "200", description = "The updated product")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR: the request is malformed")
    @ApiResponse(responseCode = "401", description = "UNAUTHENTICATED")
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: the ADMIN role is required")
    @ApiResponse(responseCode = "404", description = "PRODUCT_NOT_FOUND")
    @ApiResponse(responseCode = "409", description = "PRODUCT_STATE_CONFLICT: not allowed in the current state; "
            + "CONCURRENT_MODIFICATION: changed by another request at the same time, retry")
    @ApiResponse(responseCode = "422", description = "INVALID_PRODUCT, INVALID_PRODUCT_PRICE or INVALID_MONEY: a "
            + "business rule rejected a value (see errors[].field)")
    public ProductResponse update(@PathVariable UUID productId, @Valid @RequestBody UpdateProductRequest request) {
        return ProductResponse.of(productService.update(productId, request.toCommand()));
    }

    private static boolean isAdmin(Authentication caller) {
        return caller != null
                && caller.getAuthorities().stream().anyMatch(authority -> ADMIN.equals(authority.getAuthority()));
    }
}
