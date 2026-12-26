package com.memento3d.notification.service;

import com.memento3d.notification.infrastructure.NotificationRepository;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.shared.event.model.RealTimeEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Turns a domain event into the notification shown in the customer's bell. Both delivery paths use it: the Kafka
 * consumer, and the outbox relay when Kafka is disabled or unreachable, so the bell never depends on Kafka.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EventNotificationService {

    private static final String REFERENCE_ORDER = "ORDER";

    private final NotificationService notificationService;
    private final NotificationRepository notificationRepository;
    private final OrderRepository orderRepository;

    /**
     * Creates the notification for this event, if it deserves one. Order and payment notifications are created at most
     * once per order and type, so a redelivered event is harmless.
     *
     * <p>Runs in its own transaction: a notification that cannot be saved must not roll back the caller's whole batch.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void createFor(RealTimeEvent event) {
        if (event == null || event.getType() == null || event.getTargetUserId() == null) {
            return;
        }
        UUID userId = event.getTargetUserId();
        switch (event.getType()) {
            case "PAYMENT_STATUS_CHANGED" -> notifyPayment(event, userId);
            case "ORDER_STATUS_CHANGED" -> notifyOrderStatus(event, userId);
            case "PREVIEW_READY" -> notificationService.sendNotification(
                    userId,
                    "Mô hình 3D Preview đã sẵn sàng",
                    "Mô hình 3D xem trước của bạn đã dựng xong. Hãy mở xem ngay!",
                    "PREVIEW_READY",
                    parseUuid(event.getResourceId()),
                    "RECONSTRUCTION");
            case "MODEL_APPROVAL_REQUIRED" -> notificationService.sendNotification(
                    userId,
                    "Mô hình 3D chất lượng cao cần duyệt",
                    "Mô hình 3D chi tiết cao của bạn đã hoàn thành. Hãy kiểm tra và duyệt để xưởng tiến hành in.",
                    "MODEL_APPROVAL_REQUIRED",
                    parseUuid(event.getResourceId()),
                    "MODEL_VERSION");
            case "DIGITAL_ASSET_READY" -> notificationService.sendNotification(
                    userId,
                    "File 3D kỹ thuật số sẵn sàng tải",
                    "File mô hình 3D chất lượng cao (.GLB) của bạn đã sẵn sàng trong thư viện.",
                    "DIGITAL_ASSET_READY",
                    parseUuid(event.getResourceId()),
                    "DIGITAL_ASSET");
            default -> { }
        }
    }

    /**
     * One payment reaches this method twice: the gateway's PAYMENT_STATUS_CHANGED, which carries {@code status}, and the
     * order's PAYMENT_SUCCEEDED, which the relay renames to the same type but has no {@code status}. Only the first
     * one counts.
     */
    private void notifyPayment(RealTimeEvent event, UUID userId) {
        PaymentStatus status = parseEnum(PaymentStatus.class, data(event, "status"));
        if (status == null || !status.isPaid()) {
            return;
        }
        // The event's resource is the payment transaction; the notification must open the order.
        UUID orderId = parseUuid(data(event, "orderId"));
        if (orderId == null) {
            log.warn("Payment event {} has no orderId; no notification created", event.getEventId());
            return;
        }
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order != null && (order.getStatus() == OrderStatus.CANCELLED || order.getStatus() == OrderStatus.REFUNDED)) {
            // The money arrived after the order was closed: it is queued for refund, never announced as a success.
            sendOnce(userId, orderId, "PAYMENT_FOR_CLOSED_ORDER",
                    "Đã nhận tiền cho đơn đã đóng",
                    orderLabel(order) + " đã đóng trước khi thanh toán hoàn tất. Cửa hàng sẽ kiểm tra để hoàn tiền cho bạn.");
            return;
        }
        sendOnce(userId, orderId, "PAYMENT_SUCCESS",
                "Thanh toán thành công",
                orderLabel(order) + " đã được xác nhận thanh toán thành công.");
    }

    private void notifyOrderStatus(RealTimeEvent event, UUID userId) {
        OrderStatus status = parseEnum(OrderStatus.class, data(event, "status"));
        UUID orderId = parseUuid(data(event, "orderId"));
        // The same event is published when only the delivery details were edited; the status did not move then.
        if (status == null || orderId == null || status.name().equals(data(event, "oldStatus"))) {
            return;
        }
        switch (status) {
            case CONFIRMED -> sendOnce(userId, orderId, "ORDER_CONFIRMED",
                    "Đơn hàng đã được xác nhận",
                    orderLabel(orderId) + " đã được xác nhận và sẽ sớm được chuẩn bị.");
            case SHIPPED -> sendOnce(userId, orderId, "ORDER_SHIPPED",
                    "Đơn hàng đang được giao",
                    orderLabel(orderId) + " đã được gửi đi. Hãy để ý điện thoại để nhận hàng nhé.");
            // DELIVERED is final, so COMPLETED only happens to orders that skipped it (for example picked up in store).
            case DELIVERED, COMPLETED -> sendOnce(userId, orderId, "ORDER_DELIVERED",
                    "Đơn hàng đã hoàn tất",
                    orderLabel(orderId) + " đã được giao thành công. Cảm ơn bạn đã tin tưởng Memento3D.");
            case CANCELLED -> {
                PaymentStatus payment = parseEnum(PaymentStatus.class, data(event, "paymentStatus"));
                sendOnce(userId, orderId, "ORDER_CANCELLED",
                        "Đơn hàng đã bị hủy",
                        orderLabel(orderId) + " đã bị hủy."
                                + (payment != null && payment.isPaid()
                                ? " Cửa hàng sẽ kiểm tra để hoàn tiền cho bạn." : ""));
            }
            default -> { }
        }
    }

    private void sendOnce(UUID userId, UUID orderId, String type, String title, String message) {
        if (notificationRepository.existsByUserIdAndTypeAndReferenceId(userId, type, orderId)) {
            log.debug("Notification {} already exists for order {}", type, orderId);
            return;
        }
        notificationService.sendNotification(userId, title, message, type, orderId, REFERENCE_ORDER);
    }

    private String orderLabel(UUID orderId) {
        return orderLabel(orderRepository.findById(orderId).orElse(null));
    }

    private static String orderLabel(Order order) {
        return order != null && order.getOrderCode() != null ? "Đơn hàng " + order.getOrderCode() : "Đơn hàng của bạn";
    }

    private static String data(RealTimeEvent event, String key) {
        Object value = event.getData() != null ? event.getData().get(key) : null;
        return value != null ? value.toString() : null;
    }

    private static UUID parseUuid(String value) {
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value) {
        if (value == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
