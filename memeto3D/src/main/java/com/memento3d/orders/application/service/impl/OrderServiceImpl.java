package com.memento3d.orders.application.service.impl;

import com.memento3d.cart.domain.exception.CartEmptyException;
import com.memento3d.cart.domain.model.Cart;
import com.memento3d.cart.domain.model.CartItem;
import com.memento3d.cart.infrastructure.persistence.repository.CartRepository;
import com.memento3d.identity.domain.model.Role;
import com.memento3d.orders.api.request.CreateOrderRequest;
import com.memento3d.orders.api.request.UpdateOrderRequest;
import com.memento3d.orders.api.response.OrderListResponse;
import com.memento3d.orders.api.response.OrderResponse;
import com.memento3d.orders.application.service.OrderService;
import com.memento3d.orders.domain.exception.InvalidOrderStatusException;
import com.memento3d.orders.domain.exception.OrderAccessDeniedException;
import com.memento3d.orders.domain.exception.OrderNotFoundException;
import com.memento3d.orders.domain.model.FeasibilityStatus;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderItem;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.exception.PaymentAlreadyPaidException;
import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.products.domain.exception.ProductInactiveException;
import com.memento3d.products.domain.exception.ProductNotFoundException;
import com.memento3d.products.domain.model.Product;
import com.memento3d.products.infrastructure.persistence.repository.ProductRepository;
import com.memento3d.orders.domain.event.OrderConfirmedEvent;
import com.memento3d.orders.domain.event.OrderCancelledEvent;
import com.memento3d.orders.domain.event.OrderCompletedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import com.memento3d.payment.application.service.RefundSettlementService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderServiceImpl implements OrderService {

    private static final String DEFAULT_CURRENCY = "VND";
    private static final String FULFILLMENT_TYPE_PHYSICAL = "PHYSICAL";
    private static final String PAYMENT_TYPE_FULL = "FULL_PAYMENT";
    /** Order statuses in which a customer may cancel or change delivery details by themselves (production has not started). */
    private static final java.util.Set<OrderStatus> CUSTOMER_MODIFIABLE_STATUSES = java.util.EnumSet.of(
            OrderStatus.PENDING, OrderStatus.PENDING_PAYMENT, OrderStatus.CONFIRMED);
    /** A refund is certainly owed (money was collected for an order that will not be fulfilled). */
    private static final BigDecimal REFUND_REQUIRED_CONFIDENCE = BigDecimal.ONE;

    private final OrderRepository orderRepository;
    private final CartRepository cartRepository;
    private final ProductRepository productRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final com.memento3d.pricing.application.service.PricingEngineService pricingEngineService;
    private final com.memento3d.entitlement.application.service.EntitlementService entitlementService;
    private final com.memento3d.shared.outbox.application.service.OutboxPublisherService outboxPublisher;
    private final com.memento3d.operations.reviewqueue.application.service.ManualReviewService manualReviewService;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final com.memento3d.customization.application.service.ModelCustomizationService modelCustomizationService;
    private final com.memento3d.customization.application.service.PrintDesignService printDesignService;
    private final ObjectMapper objectMapper;
    private final com.memento3d.shared.application.service.AuditLogService auditLogService;

    private final SecureRandom random = new SecureRandom();

    @Override
    @Transactional(readOnly = true)
    public Order getOrderById(UUID orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + orderId));
    }

    /**
     * Loads the order WITH A ROW LOCK that is held until the caller's transaction ends. Payment creation relies on
     * this to serialize concurrent attempts for the same order, so it must run inside the caller's transaction.
     */
    @Override
    @Transactional
    public Order validateOrderForPayment(UUID orderId, UUID userId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + orderId));
        if (!order.getUserId().equals(userId)) {
            log.warn("Access denied: User {} does not own order {}", userId, orderId);
            throw new OrderAccessDeniedException("User is not authorized to access this order");
        }
        if(printDesignService.isCustom(orderId)) {
            printDesignService.requireReviewed(orderId);
            if(!FeasibilityStatus.ACCEPTED.matches(order.getFeasibilityStatus()) || order.getTotalPrice().signum()<=0)
                throw com.memento3d.customization.application.service.PrintDesignService.conflict("CUSTOM_QUOTE_ACCEPTANCE_REQUIRED","Accept the workshop quote before payment");
        }
        if (!order.isEligibleForPayment()) {
            log.warn("Order {} is not eligible for payment. Current status: {}, paymentStatus: {}",
                    orderId, order.getStatus(), order.getPaymentStatus());
            throw new PaymentAlreadyPaidException("Order is not eligible for payment. Status: " + order.getStatus() + ", paymentStatus: " + order.getPaymentStatus());
        }
        return order;
    }

    @Override
    @Transactional
    public void updateOrderStatusPaid(UUID orderId) {
        Order order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + orderId));
        // Callers invoke this only after moving a payment transaction to SUCCESS/PAID for the first time, so reaching
        // here for an order that is closed or already paid means money arrived that the order cannot absorb.
        // Never grant entitlements or announce a successful payment in that case: queue a refund instead.
        if (order.getStatus() == OrderStatus.CANCELLED || order.getStatus() == OrderStatus.REFUNDED) {
            requestRefundReview(order, "PAYMENT_RECEIVED_FOR_CLOSED_ORDER",
                    "Nhận được thanh toán thành công cho đơn hàng đã " + order.getStatus()
                            + ". Không cấp quyền; cần hoàn tiền cho khách hàng.",
                    RefundSettlementService.ACTION_REFUND_FULL);
            return;
        }
        if (order.getPaymentStatus() != null && order.getPaymentStatus().isPaid()) {
            requestRefundReview(order, "DUPLICATE_PAYMENT",
                    "Đơn hàng đã được thanh toán trước đó nhưng nhận thêm một giao dịch thanh toán thành công khác."
                            + " Cần hoàn lại giao dịch thừa.",
                    RefundSettlementService.ACTION_REFUND_DUPLICATE_PAYMENT);
            return;
        }
        OrderStatus statusBeforePayment = order.getStatus();
        order.markAsPaid();
        orderRepository.save(order);
        log.info("Order {} payment confirmed, status updated to {}", orderId, order.getStatus());

        // Automatically grant entitlements on successful payment
        UUID scanId = order.getScanId();
        if (scanId != null) {
            entitlementService.grantEntitlement(
                    order.getUserId(),
                    null,
                    scanId,
                    "SCAN",
                    com.memento3d.entitlement.domain.model.EntitlementType.VIEW_HIGH_QUALITY,
                    null
            );
            entitlementService.grantEntitlement(
                    order.getUserId(),
                    null,
                    scanId,
                    "SCAN",
                    com.memento3d.entitlement.domain.model.EntitlementType.DOWNLOAD_DIGITAL_MODEL,
                    null
            );
        }

        if (order.getItems() != null) {
            for (OrderItem item : order.getItems()) {
                UUID resourceId = scanId != null ? scanId : item.getId();
                entitlementService.grantEntitlement(
                        order.getUserId(),
                        item.getId(),
                        resourceId,
                        "ORDER_ITEM",
                        com.memento3d.entitlement.domain.model.EntitlementType.VIEW_HIGH_QUALITY,
                        null
                );
                entitlementService.grantEntitlement(
                        order.getUserId(),
                        item.getId(),
                        resourceId,
                        "ORDER_ITEM",
                        com.memento3d.entitlement.domain.model.EntitlementType.DOWNLOAD_DIGITAL_MODEL,
                        null
                );
            }
        }

        // Publish Outbox Event for Notification & Analytics
        outboxPublisher.publish(
                "ORDER",
                order.getId().toString(),
                "PAYMENT_SUCCEEDED",
                java.util.Map.of(
                        "orderId", order.getId(),
                        "userId", order.getUserId(),
                        "totalPrice", order.getTotalPrice(),
                        "paymentMethod", order.getPaymentMethod() != null ? order.getPaymentMethod().name() : "UNKNOWN",
                        "fulfillmentType", order.getFulfillmentType() != null ? order.getFulfillmentType() : FULFILLMENT_TYPE_PHYSICAL
                )
        );

        publishIfJustConfirmed(order, statusBeforePayment);
    }

    @Override
    @Transactional
    public OrderResponse createOrder(CreateOrderRequest request, UUID userId) {
        log.info("Creating order for user ID={}", userId);

        if(request.getModelOutputId()!=null) {
            if(request.getIdempotencyKey()==null || !request.getIdempotencyKey().matches("custom:[a-zA-Z0-9-]{1,90}"))
                throw com.memento3d.customization.application.service.PrintDesignService.conflict("CUSTOM_CHECKOUT_KEY_REQUIRED","A stable custom checkout key is required");
            printDesignService.lockCheckout(userId);
        }

        // Idempotency check: if request has idempotencyKey and order already exists, return it
        if (request.getIdempotencyKey() != null && !request.getIdempotencyKey().isBlank()) {
            Optional<Order> existingOrder = request.getModelOutputId()!=null
                ?orderRepository.findByUserIdAndIdempotencyKey(userId,request.getIdempotencyKey())
                :orderRepository.findByIdempotencyKey(request.getIdempotencyKey());
            if (existingOrder.isPresent()) {
                if(!existingOrder.get().getUserId().equals(userId))throw new OrderAccessDeniedException("Checkout key belongs to another user");
                if(request.getModelOutputId()!=null)printDesignService.assertReplay(existingOrder.get(),request);
                log.info("Returning existing order for idempotencyKey: {}", request.getIdempotencyKey());
                return OrderResponse.fromEntity(existingOrder.get());
            }
        }

        // 1. Check if user has an active cart with eager loaded items & products
        Optional<Cart> cartOpt = cartRepository.findWithItemsByCustomerId(userId);
        Cart cart = cartOpt.orElse(null);

        boolean hasCartItems = cart != null && cart.getItems() != null && !cart.getItems().isEmpty();

        String orderCode = generateOrderCode();

        Order order;
        if (request.getModelOutputId() != null) {
            order = createCustomOrder(request, userId, orderCode);
        } else if (hasCartItems) {
            order = createCartOrder(request, userId, orderCode, cart);
        } else if (request.getScanId() != null) {
            order = createScanOrder(request, userId, orderCode);
        } else {
            throw new CartEmptyException("Shopping cart is empty. Please add items to your cart before checking out.");
        }

        // If customer pre-selected CASH, create the pending CASH payment record immediately
        if (order.getPaymentMethod() == PaymentMethod.CASH) {
            createPendingCashTransaction(order, userId);
        }

        log.info("Order created successfully: ID={}, code={}, total={}", order.getId(), order.getOrderCode(), order.getTotalPrice());
        return OrderResponse.fromEntity(order);
    }

    /** E-commerce cart checkout: prices come from the catalog, the cart is cleared once the order is saved. */
    private Order createCartOrder(CreateOrderRequest request, UUID userId, String orderCode, Cart cart) {
        List<OrderItem> orderItems = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO;

        for (CartItem cartItem : cart.getItems()) {
            Product product = cartItem.getProduct();
            if (product == null) {
                product = productRepository.findById(cartItem.getProduct().getId())
                        .orElseThrow(() -> new ProductNotFoundException("Product not found: " + cartItem.getProduct().getId()));
            }

            if (!product.isPurchasable()) {
                throw new ProductInactiveException("Product '" + product.getName() + "' is no longer active or in stock");
            }
            // A cart filled before personalized products were blocked from the cart must not check out either.
            if (product.isRequiresPersonalModel()) {
                throw new com.memento3d.products.domain.exception.PersonalModelRequiredException(product.getName());
            }

            BigDecimal itemUnitPrice = product.getPrice();
            int qty = cartItem.getQuantity();
            BigDecimal itemSubtotal = itemUnitPrice.multiply(BigDecimal.valueOf(qty));
            subtotal = subtotal.add(itemSubtotal);

            Map<String, Object> custMap = null;
            if (cartItem.getCustomizationData() != null && !cartItem.getCustomizationData().isBlank()) {
                try {
                    custMap = objectMapper.readValue(cartItem.getCustomizationData(), new TypeReference<Map<String, Object>>() {});
                } catch (Exception ignored) {}
            }

            String materialSnap = custMap != null && custMap.get("material") != null ? custMap.get("material").toString() : "Chưa xác định";
            String sizeSnap = custMap != null && custMap.get("size") != null ? custMap.get("size").toString() : "Chưa xác định";
            String baseSnap = custMap != null && custMap.get("base") != null ? custMap.get("base").toString() : "Tiêu chuẩn";
            String finishSnap = custMap != null && custMap.get("finish") != null ? custMap.get("finish").toString() : "Phủ bóng UV bảo vệ";
            String skuSnap = product.getSlug() != null ? "SKU-" + product.getSlug().toUpperCase() : "SKU-" + product.getId().toString().substring(0, 8);
            String catSnap = product.getCategory() != null ? product.getCategory().getName() : "Kỷ vật 3D";
            String techSnap = materialSnap.toLowerCase().contains("resin") ? "SLA (Stereolithography)" : "FDM (Fused Deposition Modeling)";

            OrderItem orderItem = OrderItem.builder()
                    .product(product)
                    .productNameSnapshot(product.getName())
                    .unitPrice(itemUnitPrice)
                    .quantity(qty)
                    .subtotal(itemSubtotal)
                    .customizationSnapshot(cartItem.getCustomizationData())
                    .skuSnapshot(skuSnap)
                    .categoryNameSnapshot(catSnap)
                    .materialSnapshot(materialSnap)
                    .dimensionsSnapshot(sizeSnap)
                    .finishSnapshot(finishSnap)
                    .baseSnapshot(baseSnap)
                    .technologySnapshot(techSnap)
                    .build();

            orderItems.add(orderItem);
        }

        BigDecimal discountAmount = BigDecimal.ZERO;
        BigDecimal shippingFee = BigDecimal.ZERO;
        BigDecimal totalAmount = subtotal.subtract(discountAmount).add(shippingFee);

        Order order = baseOrderBuilder(request, userId, orderCode, subtotal, totalAmount)
                .discountAmount(discountAmount)
                .shippingFee(shippingFee)
                .build();

        for (OrderItem oi : orderItems) {
            order.addItem(oi);
        }

        order = orderRepository.save(order);

        // Clear customer cart
        cart.clearItems();
        cartRepository.save(cart);
        log.info("Cart cleared for user ID={}", userId);

        return order;
    }

    /**
     * Bespoke scan 3D order: the price is never taken from the client, it must come from a server-verified quote.
     * This is the only order flow that consumes a quote, so it is the only place that validates and locks one;
     * validateAndLockQuote checks ownership, expiry, single use and that the submitted amount matches the quote.
     */
    private Order createScanOrder(CreateOrderRequest request, UUID userId, String orderCode) {
        if (request.getQuoteId() == null) {
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "QUOTE_REQUIRED",
                    "Đơn hàng chế tác 3D cần một báo giá hợp lệ từ hệ thống (quoteId). Vui lòng nhận báo giá trước khi đặt hàng.");
        }
        BigDecimal finalBespokePrice = pricingEngineService
                .validateAndLockQuote(request.getQuoteId(), request.getTotalPrice(), userId)
                .getTotalAmount();

        Order order = baseOrderBuilder(request, userId, orderCode, finalBespokePrice, finalBespokePrice)
                .scanId(request.getScanId())
                .discountAmount(BigDecimal.ZERO)
                .shippingFee(BigDecimal.ZERO)
                .build();

        OrderItem scanItem = OrderItem.builder()
                .order(order)
                .productNameSnapshot("Kỷ vật 3D chân dung (Scan AI)")
                .unitPrice(finalBespokePrice)
                .quantity(1)
                .subtotal(finalBespokePrice)
                .skuSnapshot("BESPOKE-SCAN-3D")
                .categoryNameSnapshot("Tượng Chân Dung 3D")
                .materialSnapshot("High-Detail Resin SLA")
                .technologySnapshot("SLA (Stereolithography)")
                .dimensionsSnapshot("Tỷ lệ 1:10 (15-18cm)")
                .finishSnapshot("Xử lý bề mặt thủ công & Phủ UV bảo vệ")
                .baseSnapshot("Đế gỗ óc chó tự nhiên chạm tên")
                .customizationSnapshot("{\"material\": \"High-Detail Resin SLA\", \"technology\": \"SLA\", \"size\": \"15-18cm\", \"base\": \"Đế gỗ óc chó tự nhiên\"}")
                .build();
        order.addItem(scanItem);

        return orderRepository.save(order);
    }

    /**
     * Fields shared by the cart and bespoke-scan orders: request-derived defaults, PENDING status/payment and an empty
     * item list. Callers add what differs (discount, shipping fee, scan id).
     */
    private Order.OrderBuilder baseOrderBuilder(CreateOrderRequest request, UUID userId, String orderCode,
                                                BigDecimal subtotal, BigDecimal totalPrice) {
        return Order.builder()
                .orderCode(orderCode)
                .userId(userId)
                .subtotal(subtotal)
                .totalPrice(totalPrice)
                .currency(request.getCurrency() != null ? request.getCurrency() : DEFAULT_CURRENCY)
                .status(OrderStatus.PENDING)
                .fulfillmentType(request.getFulfillmentType() != null ? request.getFulfillmentType() : FULFILLMENT_TYPE_PHYSICAL)
                .paymentType(request.getPaymentType() != null ? request.getPaymentType() : PAYMENT_TYPE_FULL)
                .idempotencyKey(request.getIdempotencyKey())
                .paymentMethod(request.getPaymentMethod())
                .paymentStatus(PaymentStatus.PENDING)
                .recipientName(request.getRecipientName())
                .shippingAddress(request.getShippingAddress())
                .phone(request.getPhone())
                .note(request.getNote())
                .items(new ArrayList<>());
    }

    private void createPendingCashTransaction(Order order, UUID userId) {
        String merchantTxId = "TX-CASH-" + System.currentTimeMillis() + "-" + (1000 + random.nextInt(9000));
        PaymentTransaction cashTx = PaymentTransaction.builder()
                .orderId(order.getId())
                .userId(userId)
                .paymentMethod(PaymentMethod.CASH)
                .provider("CASH")
                .amount(order.getTotalPrice())
                .currency(order.getCurrency())
                .status(PaymentStatus.PENDING)
                .merchantTransactionId(merchantTxId)
                .requestId(UUID.randomUUID().toString())
                .build();
        paymentTransactionRepository.save(cashTx);
        log.info("Created PENDING Cash transaction ID={} for order ID={}", cashTx.getId(), order.getId());
    }

    private Product requirePurchasableProduct(UUID productId) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ProductNotFoundException("Product not found: " + productId));
        if (!product.isPurchasable()) {
            throw new ProductInactiveException("Product '" + product.getName() + "' is no longer active or in stock");
        }
        return product;
    }

    private Order createCustomOrder(CreateOrderRequest request,UUID userId,String code) {
        if(request.getQuoteId()!=null || request.getTotalPrice()!=null || request.getRequestedHeightCm()==null
            || request.getRequestedHeightCm()<8 || request.getRequestedHeightCm()>20)
            throw com.memento3d.customization.application.service.PrintDesignService.conflict("INVALID_CUSTOM_PRINT_REQUEST","Select height 8–20 cm; the workshop provides the price");
        var snapshot=modelCustomizationService.freeze(request.getModelOutputId(),request.getFitResultId(),request.getCustomizationRevision(),userId);
        if(request.getScanId()!=null&&!request.getScanId().equals(snapshot.scanId()))throw new OrderAccessDeniedException("Model and scan do not match");
        var order=Order.builder().orderCode(code).userId(userId).scanId(snapshot.scanId()).subtotal(BigDecimal.ZERO)
            .totalPrice(BigDecimal.ZERO).currency(DEFAULT_CURRENCY).status(OrderStatus.PENDING).feasibilityStatus(FeasibilityStatus.PENDING_REVIEW.name())
            .fulfillmentType(FULFILLMENT_TYPE_PHYSICAL).paymentType(PAYMENT_TYPE_FULL).idempotencyKey(request.getIdempotencyKey())
            .paymentStatus(PaymentStatus.PENDING).recipientName(request.getRecipientName()).shippingAddress(request.getShippingAddress())
            .phone(request.getPhone()).note(request.getNote()).build();
        var chosen=request.getRequestedProduct();
        Product product=chosen==null?null:requirePurchasableProduct(chosen.getProductId());
        var summary=new LinkedHashMap<String,Object>(Map.of("kind","CUSTOM_PRINT_V1","modelOutputId",snapshot.modelOutputId(),"fitResultId",snapshot.fitResultId(),
            "revision",snapshot.revision(),"selection",snapshot.selection(),"assets",snapshot.assets().stream().map(a->Map.of("name",a.name(),"slot",a.slot(),"assetVersionId",a.assetVersionId())).toList(),
            "requestedHeightCm",request.getRequestedHeightCm(),"material","Resin SLA — workshop review required"));
        if(chosen!=null) {
            // The name and listed price come from the catalog, never from the client. The workshop still sets the real price.
            summary.put("requestedProduct",com.memento3d.customization.application.service.RequestedProduct.of(chosen,product));
            if(chosen.getNote()!=null)summary.put("personalization",chosen.getNote());
        }
        var item=OrderItem.builder().product(product).productNameSnapshot(product==null?"Kỷ vật 3D tùy chỉnh":product.getName())
            .baseSnapshot(chosen==null?null:chosen.getBase()).unitPrice(BigDecimal.ZERO).quantity(1).subtotal(BigDecimal.ZERO)
            .skuSnapshot("CUSTOM-PRINT-V1").materialSnapshot("Resin SLA").technologySnapshot("SLA").dimensionsSnapshot(request.getRequestedHeightCm()+" cm")
            .customizationSnapshot(printDesignService.json(summary)).build();
        order.addItem(item);

        order = orderRepository.saveAndFlush(order);

// Lấy OrderItem từ Order đã được persist
        OrderItem persistedItem = order.getItems().stream()
                .filter(oi -> "CUSTOM-PRINT-V1".equals(oi.getSkuSnapshot()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Custom OrderItem not found after saving Order"
                ));

        if (persistedItem.getId() == null) {
            throw new IllegalStateException(
                    "Custom OrderItem ID is null after saveAndFlush"
            );
        }

        printDesignService.attach(
                order,
                persistedItem,
                snapshot,
                request.getRequestedHeightCm()
        );
        return order;
    }

    @Override
    @Transactional(readOnly = true)
    public OrderListResponse getUserOrders(UUID userId, Role userRole, String query, OrderStatus status, int page, int limit) {
        int pageIndex = Math.max(page - 1, 0);
        int pageSize = limit > 0 ? Math.min(limit, 100) : 20;
        Pageable pageable = PageRequest.of(pageIndex, pageSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        boolean isStaff = (userRole == Role.ROLE_ADMIN 
                || userRole == Role.ROLE_MANAGER 
                || userRole == Role.ROLE_OPERATOR);
        UUID targetUserId = isStaff ? null : userId;
        String trimmedQuery = query != null && !query.isBlank() ? query.trim() : null;

        Page<Order> orderPage = orderRepository.searchUserOrders(targetUserId, trimmedQuery, status, pageable);

        // Batch initialize items for current page (avoids N+1 query via @BatchSize(50))
        for (Order o : orderPage.getContent()) {
            if (o.getItems() != null) {
                o.getItems().size();
            }
        }

        return OrderListResponse.builder()
                .orders(orderPage.getContent().stream().map(o -> OrderResponse.fromEntity(o, isStaff)).toList())
                .page(page)
                .limit(pageSize)
                .total(orderPage.getTotalElements())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public OrderListResponse getMyOrders(UUID userId, String query, OrderStatus status, int page, int limit) {
        return getUserOrders(userId, Role.ROLE_USER, query, status, page, limit);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderListResponse getManagerOrders(String query, OrderStatus status, int page, int limit) {
        int pageIndex = Math.max(page - 1, 0);
        int pageSize = limit > 0 ? Math.min(limit, 100) : 20;
        Pageable pageable = PageRequest.of(pageIndex, pageSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        String trimmedQuery = query != null && !query.isBlank() ? query.trim() : null;
        Page<Order> orderPage = orderRepository.searchManagerOrders(trimmedQuery, status, pageable);

        // Batch initialize items for current page (avoids N+1 query via @BatchSize(50))
        for (Order o : orderPage.getContent()) {
            if (o.getItems() != null) {
                o.getItems().size();
            }
        }

        return OrderListResponse.builder()
                .orders(orderPage.getContent().stream().map(o -> OrderResponse.fromEntity(o, true)).toList())
                .page(page)
                .limit(pageSize)
                .total(orderPage.getTotalElements())
                .build();
    }

    @Override
    @Transactional
    public OrderResponse updateOrderStatus(UUID orderId, OrderStatus nextStatus, UUID managerId, Role role) {
        Order order = getOrderById(orderId);
        boolean isStaff = (role == Role.ROLE_ADMIN || role == Role.ROLE_MANAGER || role == Role.ROLE_OPERATOR);
        if (!isStaff) {
            throw new OrderAccessDeniedException("Only staff (Admin, Manager or Operator) can update order status");
        }

        if (!order.canTransitionTo(nextStatus)) {
            throw new InvalidOrderStatusException("Cannot transition order from " + order.getStatus() + " to " + nextStatus);
        }
        requireCustomProductionTransition(order,nextStatus);
        requirePaidBeforeConfirmation(order, nextStatus);

        OrderStatus previousStatus = order.getStatus();
        order.moveTo(nextStatus);
        Order saved = orderRepository.save(order);
        log.info("Manager ID={} updated order ID={} status to {}", managerId, orderId, nextStatus);

        publishOrderStatusChanged(saved, previousStatus, "PENDING");

        publishIfJustConfirmed(saved, previousStatus);
        if (nextStatus == OrderStatus.DELIVERED || nextStatus == OrderStatus.COMPLETED) {
            applicationEventPublisher.publishEvent(new OrderCompletedEvent(saved.getId()));
        }

        if (nextStatus == OrderStatus.CANCELLED) {
            onOrderCancelled(saved, managerId, previousStatus);
        } else {
            auditStatusChanged(saved, managerId, previousStatus);
        }

        return OrderResponse.fromEntity(saved);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderResponse getOrderDetail(UUID orderId, UUID userId, Role userRole) {
        Order order = orderRepository.findWithItemsById(orderId)
                .or(() -> orderRepository.findById(orderId))
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + orderId));
        boolean isStaff = (userRole == Role.ROLE_ADMIN 
                || userRole == Role.ROLE_MANAGER 
                || userRole == Role.ROLE_OPERATOR);
        if (!isStaff && !order.getUserId().equals(userId)) {
            log.warn("Access denied: User {} cannot view order {}", userId, orderId);
            throw new OrderAccessDeniedException("You are not authorized to view this order");
        }
        return OrderResponse.fromEntity(order, isStaff);
    }

    @Override
    @Transactional
    public OrderResponse updateOrder(UUID orderId, UpdateOrderRequest request, UUID userId, Role userRole) {
        Order order = getOrderById(orderId);
        boolean isStaff = (userRole == Role.ROLE_ADMIN 
                || userRole == Role.ROLE_MANAGER 
                || userRole == Role.ROLE_OPERATOR);
        if (!isStaff && !order.getUserId().equals(userId)) {
            throw new OrderAccessDeniedException("You are not authorized to update this order");
        }

        // The controller only checks that the caller is authenticated, so the rule lives here: a customer may change
        // recipient/address/phone only before production starts (an order that is shipping must not be redirected).
        boolean changesDeliveryDetails = hasText(request.getRecipientName())
                || hasText(request.getShippingAddress())
                || hasText(request.getPhone());
        if (!isStaff && changesDeliveryDetails && !CUSTOMER_MODIFIABLE_STATUSES.contains(order.getStatus())) {
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ORDER_NOT_EDITABLE",
                    "Đơn hàng đang ở trạng thái " + order.getStatus() + " nên không thể thay đổi thông tin giao hàng. Vui lòng liên hệ cửa hàng.");
        }

        if (request.getRecipientName() != null && !request.getRecipientName().isBlank()) {
            order.setRecipientName(request.getRecipientName());
        }
        if (request.getShippingAddress() != null && !request.getShippingAddress().isBlank()) {
            order.setShippingAddress(request.getShippingAddress());
        }
        if (request.getPhone() != null && !request.getPhone().isBlank()) {
            order.setPhone(request.getPhone());
        }

        OrderStatus previousStatus = order.getStatus();
        if (request.getStatus() != null) {
            if (!isStaff) {
                throw new OrderAccessDeniedException("Only staff (Admin / Manager) can update order status directly");
            }
            if (!order.canTransitionTo(request.getStatus())) {
                throw new InvalidOrderStatusException("Cannot transition order from " + order.getStatus() + " to " + request.getStatus());
            }
            requireCustomProductionTransition(order,request.getStatus());
            requirePaidBeforeConfirmation(order, request.getStatus());
            order.moveTo(request.getStatus());
        }

        Order updated = orderRepository.save(order);
        log.info("Order {} updated successfully", orderId);

        publishOrderStatusChanged(updated, previousStatus, "PENDING");

        publishIfJustConfirmed(updated, previousStatus);
        if (request.getStatus() == OrderStatus.DELIVERED || request.getStatus() == OrderStatus.COMPLETED) {
            applicationEventPublisher.publishEvent(new OrderCompletedEvent(updated.getId()));
        }

        if (request.getStatus() == OrderStatus.CANCELLED) {
            onOrderCancelled(updated, userId, previousStatus);
        } else if (request.getStatus() != null) {
            auditStatusChanged(updated, userId, previousStatus);
        }

        return OrderResponse.fromEntity(updated);
    }

    @Override
    @Transactional
    public void cancelOrder(UUID orderId, UUID userId, Role userRole) {
        Order order = getOrderById(orderId);
        boolean isStaff = (userRole == Role.ROLE_ADMIN 
                || userRole == Role.ROLE_MANAGER 
                || userRole == Role.ROLE_OPERATOR);
        if (!isStaff && !order.getUserId().equals(userId)) {
            throw new OrderAccessDeniedException("You are not authorized to cancel this order");
        }

        if (order.getStatus() == OrderStatus.COMPLETED || order.getStatus() == OrderStatus.DELIVERED) {
            throw new InvalidOrderStatusException("Cannot cancel an order that has already been delivered or completed.");
        }

        if (order.getStatus() == OrderStatus.REFUNDED) {
            throw new InvalidOrderStatusException("Cannot cancel an order that has already been refunded.");
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            log.info("Order {} is already cancelled; ignoring repeated cancel request", orderId);
            return;
        }

        if (!isStaff && !CUSTOMER_MODIFIABLE_STATUSES.contains(order.getStatus())) {
            // A customer may only cancel before production starts. PRINTING/READY used to enqueue a manual review and
            // then throw in the same transaction (so the review was rolled back and never saved); until the business
            // decides whether such requests need a manual review (open question 3) they are simply refused.
            boolean inProduction = order.getStatus() == OrderStatus.PRINTING || order.getStatus() == OrderStatus.READY;
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    inProduction ? "ORDER_IN_PRODUCTION" : "ORDER_NOT_CANCELLABLE",
                    inProduction
                            ? "Đơn hàng đang trong quá trình chế tác in 3D nên không thể hủy. Vui lòng liên hệ cửa hàng để được hỗ trợ."
                            : "Đơn hàng đang ở trạng thái " + order.getStatus() + " nên không thể hủy. Vui lòng liên hệ cửa hàng để được hỗ trợ.");
        }

        OrderStatus previousStatus = order.getStatus();
        order.cancel();
        Order saved = orderRepository.save(order);
        log.info("Order {} cancelled by user {} (role: {})", orderId, userId, userRole);

        publishOrderStatusChanged(saved, previousStatus, "CANCELLED");
        onOrderCancelled(saved, userId, previousStatus);
    }

    @Override
    @Transactional
    public boolean cancelIfPaymentWindowExpired(UUID orderId, Instant createdBefore, Instant attemptGraceCutoff) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getCreatedAt() == null || !order.getCreatedAt().isBefore(createdBefore)) {
            return false;
        }
        // Only an order that is still waiting for payment: unpaid and payable. This deliberately excludes orders that
        // are waiting for the workshop quote / customer acceptance, which are not "waiting for payment" yet.
        if (!order.isEligibleForPayment()) {
            return false;
        }
        // Re-checked under the lock: the customer may have switched to cash on delivery since the job picked this order.
        if (order.getPaymentMethod() == PaymentMethod.CASH) {
            return false;
        }
        boolean paymentInFlight = paymentTransactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING).stream()
                .anyMatch(tx -> tx.getCreatedAt() != null && tx.getCreatedAt().isAfter(attemptGraceCutoff));
        if (paymentInFlight) {
            return false;
        }

        OrderStatus previousStatus = order.getStatus();
        order.cancel();
        Order saved = orderRepository.save(order);
        log.info("Order {} cancelled automatically: still unpaid after its payment window (created {})",
                saved.getOrderCode(), saved.getCreatedAt());
        publishOrderStatusChanged(saved, previousStatus, "CANCELLED");
        onOrderCancelled(saved, null, previousStatus);
        return true;
    }

    /**
     * Everything that must follow once an order has been cancelled, whoever cancelled it: money already collected
     * is queued for refund (the order is NOT marked REFUNDED until a person actually refunds it), and print jobs
     * that have not started are cancelled.
     */
    private void onOrderCancelled(Order order, UUID actorId, OrderStatus previousStatus) {
        audit(actorId, "ORDER_CANCELLED", order,
                "{\"status\":\"" + previousStatus + "\",\"paymentStatus\":\"" + order.getPaymentStatus() + "\"}",
                "{\"status\":\"" + order.getStatus() + "\",\"paymentStatus\":\"" + order.getPaymentStatus() + "\"}");
        cancelOpenPaymentTransactions(order.getId(), "Order cancelled");
        if (order.getPaymentStatus() != null && order.getPaymentStatus().isPaid()) {
            requestRefundReview(order, "ORDER_CANCELLED_AFTER_PAYMENT",
                    "Đơn hàng đã thanh toán nhưng bị hủy. Cần hoàn tiền cho khách hàng.",
                    RefundSettlementService.ACTION_REFUND_FULL);
        }
        applicationEventPublisher.publishEvent(new OrderCancelledEvent(order.getId(), actorId));
    }

    /**
     * Announces a confirmed order (confirmation email) only when it has just become CONFIRMED. A COD order is confirmed
     * first and paid on delivery, so its payment must not announce it a second time.
     */
    private void publishIfJustConfirmed(Order order, OrderStatus previousStatus) {
        if (order.getStatus() == OrderStatus.CONFIRMED && previousStatus != OrderStatus.CONFIRMED) {
            applicationEventPublisher.publishEvent(new OrderConfirmedEvent(order.getId()));
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void auditStatusChanged(Order order, UUID actorId, OrderStatus previousStatus) {
        audit(actorId, "STATUS_CHANGED", order,
                "{\"status\":\"" + previousStatus + "\"}",
                "{\"status\":\"" + order.getStatus() + "\"}");
    }

    /** Records who did what to an order. {@code actorId} is null for system actions (for example automatic expiry). */
    private void audit(UUID actorId, String action, Order order, String beforeData, String afterData) {
        auditLogService.log(actorId, action, "Order", order.getId().toString(), beforeData, afterData);
    }

    /**
     * Cancels the order's open (PENDING) payment transactions. This only stops our side from treating them as
     * payable; a gateway callback that still arrives is handled by {@link #updateOrderStatusPaid} (a payment for a
     * closed order is queued for refund, never silently accepted).
     */
    private void cancelOpenPaymentTransactions(UUID orderId, String reason) {
        for (PaymentTransaction tx : paymentTransactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING)) {
            tx.markCancelled(reason);
            paymentTransactionRepository.save(tx);
            log.info("Cancelled pending payment transaction {} of order {}: {}", tx.getId(), orderId, reason);
        }
    }

    /** Queues a REFUND manual review for the order (deduplicated per order while a review is still pending). */
    private void requestRefundReview(Order order, String reasonCode, String details, String suggestedAction) {
        manualReviewService.enqueueReview(
                com.memento3d.operations.reviewqueue.domain.model.ReviewType.REFUND,
                com.memento3d.operations.reviewqueue.domain.model.ReviewPriority.HIGH,
                order.getId(),
                order.getOrderCode(),
                order.getUserId(),
                REFUND_REQUIRED_CONFIDENCE,
                reasonCode,
                details,
                suggestedAction
        );
        log.warn("Refund review queued for order {} ({}): {}", order.getOrderCode(), reasonCode, details);
    }

    /**
     * Publishes the ORDER_STATUS_CHANGED outbox event. It is also published when only delivery details changed, so
     * {@code oldStatus} lets consumers tell the two apart. {@code fallbackPaymentStatus} is reported when the order has
     * no payment status yet. An order without a user is a data error and fails loudly instead of being attributed
     * to a made-up user id.
     */
    private void publishOrderStatusChanged(Order order, OrderStatus previousStatus, String fallbackPaymentStatus) {
        if (order.getUserId() == null) {
            throw new IllegalStateException(
                    "Cannot publish ORDER_STATUS_CHANGED for order " + order.getId() + ": order has no user");
        }
        outboxPublisher.publish(
                "ORDER",
                order.getId().toString(),
                "ORDER_STATUS_CHANGED",
                java.util.Map.of(
                        "orderId", order.getId(),
                        "userId", order.getUserId(),
                        "oldStatus", previousStatus.name(),
                        "status", order.getStatus().name(),
                        "paymentStatus", order.getPaymentStatus() != null ? order.getPaymentStatus().name() : fallbackPaymentStatus
                )
        );
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, Long> getOrderStatusCounts(UUID userId, Role role) {
        boolean isStaff = (role == Role.ROLE_ADMIN || role == Role.ROLE_MANAGER || role == Role.ROLE_OPERATOR);
        List<Object[]> rows = isStaff
                ? orderRepository.countOrdersGroupedByStatus()
                : orderRepository.countOrdersGroupedByStatusForUser(userId);

        Map<String, Long> counts = new HashMap<>();
        long total = 0;
        if (rows != null) {
            for (Object[] r : rows) {
                if (r != null && r.length >= 2 && r[0] != null) {
                    String st = r[0].toString();
                    long c = ((Number) r[1]).longValue();
                    counts.put(st, c);
                    total += c;
                }
            }
        }
        counts.put("ALL", total);
        return counts;
    }

    @Override
    @Transactional
    public OrderResponse reviewFeasibility(UUID orderId, com.memento3d.orders.api.request.OrderFeasibilityReviewRequest request, UUID managerId, Role role) {
        boolean isStaff = (role == Role.ROLE_ADMIN || role == Role.ROLE_MANAGER || role == Role.ROLE_OPERATOR);
        if (!isStaff) {
            throw new OrderAccessDeniedException("Chỉ Quản lý hoặc Kỹ thuật viên xưởng mới có quyền kiểm tra khả năng sản xuất");
        }

        Order order = getOrderById(orderId);
        requireReviewable(order);

        OrderStatus statusBeforeReview = order.getStatus();
        String decision = request.getEffectiveDecision() != null ? request.getEffectiveDecision().trim().toUpperCase() : FeasibilityStatus.FEASIBLE.name();
        if(printDesignService.isCustom(orderId)&&request.getRevisionGlbUrl()!=null&&!request.getRevisionGlbUrl().isBlank())
            throw com.memento3d.customization.application.service.PrintDesignService.conflict("CUSTOM_SNAPSHOT_IMMUTABLE","A custom order cannot replace its frozen file; revise the personal design and submit a new order");
        BigDecimal finalPrice = request.getEffectiveFinalPrice();

        if(FeasibilityStatus.FEASIBLE.matches(decision)&&printDesignService.isCustom(orderId)) {
            printDesignService.requireReviewed(orderId);
            if(finalPrice==null || finalPrice.signum()<=0)throw com.memento3d.customization.application.service.PrintDesignService.conflict("CUSTOM_PRICE_REQUIRED","Provide a positive workshop quote");
        }

        boolean madeToOrder = order.getScanId() != null || printDesignService.isCustom(orderId);
        if (!madeToOrder) {
            requireListedPriceKept(order, finalPrice);
        }

        order.setReviewedBy(managerId);
        order.setReviewedAt(Instant.now());
        order.setFeasibilityNotes(request.getNotes());

        if (request.getEstimatedDays() != null) {
            order.setEstimatedProductionDays(request.getEstimatedDays());
        }

        if (request.getRevisionGlbUrl() != null && !request.getRevisionGlbUrl().isBlank()) {
            order.setRevisionGlbUrl(request.getRevisionGlbUrl().trim());
        }

        if (FeasibilityStatus.FEASIBLE.matches(decision)) {
            order.setFeasibilityStatus(FeasibilityStatus.FEASIBLE.name());
            if (madeToOrder && finalPrice != null && finalPrice.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal discount = order.getDiscountAmount() != null ? order.getDiscountAmount() : BigDecimal.ZERO;
                BigDecimal shipping = order.getShippingFee() != null ? order.getShippingFee() : BigDecimal.ZERO;
                BigDecimal previousTotal = order.getTotalPrice();
                order.setSubtotal(finalPrice);
                order.setTotalPrice(finalPrice.subtract(discount).add(shipping));
                if(printDesignService.isCustom(orderId))for(var item:order.getItems()) {
                    item.setUnitPrice(finalPrice);item.setSubtotal(finalPrice);
                }
                // A payment attempt opened for the old price must not stay payable: the customer would pay the old
                // amount and the order would be marked paid at the wrong price.
                if (previousTotal == null || previousTotal.compareTo(order.getTotalPrice()) != 0) {
                    cancelOpenPaymentTransactions(orderId, "Order price changed from " + previousTotal + " to " + order.getTotalPrice());
                    audit(managerId, "PRICE_CHANGED", order,
                            "{\"totalPrice\":\"" + previousTotal + "\"}",
                            "{\"totalPrice\":\"" + order.getTotalPrice() + "\"}");
                }
            }
            log.info("Order ID={} approved as FEASIBLE by manager ID={}", orderId, managerId);
        } else if (FeasibilityStatus.REVISION_REQUESTED.matches(decision)) {
            order.setFeasibilityStatus(FeasibilityStatus.REVISION_REQUESTED.name());
            log.info("Order ID={} marked as REVISION_REQUESTED by manager ID={}", orderId, managerId);
        } else if (FeasibilityStatus.REJECTED.matches(decision)) {
            order.setFeasibilityStatus(FeasibilityStatus.REJECTED.name());
            order.cancel();
            log.info("Order ID={} marked as REJECTED (CANCELLED) by manager ID={}", orderId, managerId);
        } else {
            throw new IllegalArgumentException("Quyết định kiểm tra không hợp lệ: " + decision);
        }

        Order saved = orderRepository.save(order);

        // Outbox notification to customer
        outboxPublisher.publish(
                "ORDER",
                saved.getId().toString(),
                "ORDER_FEASIBILITY_REVIEWED",
                java.util.Map.of(
                        "orderId", saved.getId(),
                        "userId", saved.getUserId(),
                        "decision", decision,
                        "notes", order.getFeasibilityNotes() != null ? order.getFeasibilityNotes() : "",
                        "totalPrice", saved.getTotalPrice()
                )
        );

        if (saved.getStatus() == OrderStatus.CANCELLED) {
            publishOrderStatusChanged(saved, statusBeforeReview, "CANCELLED");
            onOrderCancelled(saved, managerId, statusBeforeReview);
        }

        return OrderResponse.fromEntity(saved, true);
    }

    @Override
    @Transactional
    public OrderResponse acceptWorkshopQuotation(UUID orderId, UUID customerId) {
        Order order = getOrderById(orderId);
        if(printDesignService.isCustom(orderId))printDesignService.requireReviewed(orderId);
        if (!order.getUserId().equals(customerId)) {
            throw new OrderAccessDeniedException("Bạn không có quyền thao tác trên đơn hàng của người dùng khác");
        }

        if (!FeasibilityStatus.FEASIBLE.matchesIgnoreCase(order.getFeasibilityStatus()) && !FeasibilityStatus.REVISION_REQUESTED.matchesIgnoreCase(order.getFeasibilityStatus())) {
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "ORDER_NOT_AWAITING_APPROVAL",
                    "Đơn hàng hiện không ở trạng thái chờ khách hàng duyệt báo giá hoặc mẫu chỉnh sửa");
        }

        order.setCustomerAcceptedAt(Instant.now());
        order.setFeasibilityStatus(FeasibilityStatus.ACCEPTED.name());
        Order saved = orderRepository.save(order);
        log.info("Customer ID={} accepted workshop quotation/revision for order ID={}", customerId, orderId);

        outboxPublisher.publish(
                "ORDER",
                saved.getId().toString(),
                "CUSTOMER_ACCEPTED_QUOTATION",
                java.util.Map.of(
                        "orderId", saved.getId(),
                        "userId", saved.getUserId(),
                        "totalPrice", saved.getTotalPrice()
                )
        );

        return OrderResponse.fromEntity(saved, false);
    }

    /**
     * The workshop may only review an order that is still being quoted: not confirmed, not paid, and not accepted by the
     * customer. Afterwards the order can only be cancelled through the normal status change.
     */
    private void requireReviewable(Order order) {
        boolean beforeConfirmation = order.getStatus() == OrderStatus.PENDING || order.getStatus() == OrderStatus.PENDING_PAYMENT;
        boolean paid = order.getPaymentStatus() != null && order.getPaymentStatus().isPaid();
        boolean acceptedByCustomer = order.getCustomerAcceptedAt() != null
                || FeasibilityStatus.ACCEPTED.matchesIgnoreCase(order.getFeasibilityStatus());
        if (!beforeConfirmation || paid || acceptedByCustomer) {
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ORDER_NOT_REVIEWABLE",
                    "Đơn này không còn ở bước duyệt báo giá.");
        }
    }

    /** A ready-made item was ordered at its listed price, so a review may repeat that price but never change it. */
    private void requireListedPriceKept(Order order, BigDecimal reviewedPrice) {
        if (reviewedPrice == null
                || reviewedPrice.compareTo(order.getTotalPrice()) == 0
                || (order.getSubtotal() != null && reviewedPrice.compareTo(order.getSubtotal()) == 0)) {
            return;
        }
        throw new com.memento3d.shared.exception.BusinessException(
                org.springframework.http.HttpStatus.CONFLICT,
                "ORDER_PRICE_IMMUTABLE",
                "Khách đã đặt món bán sẵn theo giá niêm yết nên không thể đổi giá đơn này.");
    }

    private String generateOrderCode() {
        String datePart = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        String sequencePart = String.format("%06d", orderRepository.nextOrderCodeSequence());
        return "ORD-" + datePart + "-" + sequencePart;
    }
    /**
     * An order may only be CONFIRMED (and so enter production) once it is cleared for production: it has been paid,
     * or it is a cash-on-delivery order whose cash payment is still open. A COD customer pays the courier on delivery,
     * so the cash is confirmed later, and must be before the order can be DELIVERED or COMPLETED.
     */
    private void requirePaidBeforeConfirmation(Order order, OrderStatus next) {
        boolean paid = order.getPaymentStatus() != null && order.getPaymentStatus().isPaid();
        if (next == OrderStatus.CONFIRMED && !paid && !hasOpenCashOnDeliveryPayment(order)) {
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "ORDER_NOT_PAID",
                    "Đơn hàng chưa được thanh toán nên không thể xác nhận để sản xuất.");
        }
        if ((next == OrderStatus.DELIVERED || next == OrderStatus.COMPLETED) && !paid) {
            throw new com.memento3d.shared.exception.BusinessException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "COD_CASH_NOT_CONFIRMED",
                    "Cần xác nhận đã thu tiền mặt trước khi hoàn tất giao hàng cho đơn này.");
        }
    }

    /** True when the order is unpaid and has a still-open CASH (cash on delivery) payment transaction. */
    private boolean hasOpenCashOnDeliveryPayment(Order order) {
        if (order.getPaymentStatus() != PaymentStatus.PENDING) {
            return false;
        }
        return paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING).stream()
                .anyMatch(tx -> tx.getPaymentMethod() == com.memento3d.payment.domain.model.PaymentMethod.CASH);
    }

    private void requireCustomProductionTransition(Order order,OrderStatus next) {
        if(printDesignService.isCustom(order.getId())&&List.of(OrderStatus.CONFIRMED,OrderStatus.PROCESSING,OrderStatus.PRINTING,OrderStatus.READY).contains(next)) {
            printDesignService.requireReviewed(order.getId());
            if(!FeasibilityStatus.ACCEPTED.matches(order.getFeasibilityStatus()) || order.getPaymentStatus() == null || !order.getPaymentStatus().isPaid())
                throw com.memento3d.customization.application.service.PrintDesignService.conflict("CUSTOM_ORDER_NOT_PAID","Accept and pay the workshop quote before production");
        }
    }
}
