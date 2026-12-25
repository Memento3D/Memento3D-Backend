package com.memento3d.orders.api.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Catalog product, and the options chosen on its page, that a custom print order is meant to become. "
        + "It tells the workshop what to quote; it never sets the price.")
public class RequestedProductRequest {

    @NotNull(message = "Product ID is required")
    private UUID productId;

    @NotNull(message = "Quantity is required")
    @Min(value = 1, message = "Quantity must be at least 1")
    @Max(value = 99, message = "Quantity must not exceed 99")
    private Integer quantity;

    @Size(max = 100, message = "Size must not exceed 100 characters")
    private String size;

    @Size(max = 100, message = "Material must not exceed 100 characters")
    private String material;

    @Size(max = 100, message = "Base must not exceed 100 characters")
    private String base;

    @Size(max = 500, message = "Product note must not exceed 500 characters")
    private String note;
}
