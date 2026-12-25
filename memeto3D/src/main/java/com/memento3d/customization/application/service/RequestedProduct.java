package com.memento3d.customization.application.service;

import com.memento3d.orders.api.request.RequestedProductRequest;
import com.memento3d.products.domain.model.Product;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/** Snapshot of the catalog product a custom print order started from, stored in the order item's customization JSON. */
public record RequestedProduct(UUID productId, String name, BigDecimal listedPrice, int quantity,
                               String size, String material, String base, String note) {

    public static RequestedProduct of(RequestedProductRequest request, Product product) {
        return new RequestedProduct(product.getId(), product.getName(), product.getPrice(), request.getQuantity(),
                request.getSize(), request.getMaterial(), request.getBase(), request.getNote());
    }

    /** Compares only what the customer sent: the catalog name and price may have changed since the order was placed. */
    boolean matches(RequestedProductRequest request) {
        return Objects.equals(productId, request.getProductId()) && Objects.equals(quantity, request.getQuantity())
                && Objects.equals(size, request.getSize()) && Objects.equals(material, request.getMaterial())
                && Objects.equals(base, request.getBase()) && Objects.equals(note, request.getNote());
    }
}
