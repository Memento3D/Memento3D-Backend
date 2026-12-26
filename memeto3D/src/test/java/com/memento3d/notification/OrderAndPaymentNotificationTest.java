package com.memento3d.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memento3d.notification.domain.model.Notification;
import com.memento3d.notification.infrastructure.NotificationRepository;
import com.memento3d.notification.service.EventNotificationService;
import com.memento3d.notification.service.NotificationServiceImpl;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.shared.event.infrastructure.kafka.KafkaEventConsumer;
import com.memento3d.shared.event.infrastructure.kafka.KafkaEventPublisher;
import com.memento3d.shared.event.infrastructure.outbox.OutboxRelayScheduler;
import com.memento3d.shared.event.infrastructure.persistence.repository.ProcessedEventRepository;
import com.memento3d.shared.event.infrastructure.sse.SseEmitterManager;
import com.memento3d.shared.event.model.RealTimeEvent;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import com.memento3d.shared.outbox.infrastructure.persistence.repository.TransactionalOutboxRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** From an outbox row to the customer's bell, over every delivery path, against a real SQL engine. */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({OutboxRelayScheduler.class, KafkaEventConsumer.class, EventNotificationService.class,
        NotificationServiceImpl.class, OutboxPublisherService.class, OrderAndPaymentNotificationTest.Json.class})
class OrderAndPaymentNotificationTest {

    @TestConfiguration
    static class Json {
        @Bean
        ObjectMapper testObjectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

    enum Delivery { KAFKA_OFF, KAFKA_ON, KAFKA_DOWN }

    @Autowired private OutboxRelayScheduler relay;
    @Autowired private KafkaEventConsumer consumer;
    @Autowired private OutboxPublisherService outbox;
    @Autowired private NotificationRepository notifications;
    @Autowired private OrderRepository orders;
    @Autowired private TransactionalOutboxRepository outboxRows;
    @Autowired private ProcessedEventRepository processedEvents;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ObjectMapper objectMapper;
    @MockitoBean private KafkaEventPublisher kafka;
    @MockitoBean private SseEmitterManager sse;

    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    @AfterEach
    void cleanUp() {
        notifications.deleteAll();
        outboxRows.deleteAll();
        processedEvents.deleteAll();
        orders.deleteAll(orders.findAll().stream().filter(o -> o.getUserId().equals(userId)).toList());
    }

    private void use(Delivery delivery) {
        ReflectionTestUtils.setField(relay, "kafkaEnabled", delivery != Delivery.KAFKA_OFF);
        if (delivery == Delivery.KAFKA_ON) {
            doAnswer(call -> {
                consumer.consumeEvent(objectMapper.writeValueAsString(call.getArgument(1, RealTimeEvent.class)));
                return null;
            }).when(kafka).publish(any(), any());
        } else if (delivery == Delivery.KAFKA_DOWN) {
            doThrow(new RuntimeException("broker down")).when(kafka).publish(any(), any());
        }
    }

    private Order order(OrderStatus status, PaymentStatus paymentStatus) {
        return orders.saveAndFlush(Order.builder()
                .orderCode("ORD-N-" + UUID.randomUUID().toString().substring(0, 8)).userId(userId)
                .totalPrice(new BigDecimal("1000")).subtotal(new BigDecimal("1000"))
                .status(status).paymentStatus(paymentStatus).build());
    }

    private void publish(String aggregateType, UUID aggregateId, String eventType, Map<String, Object> payload) {
        new TransactionTemplate(transactionManager).executeWithoutResult(
                tx -> outbox.publish(aggregateType, aggregateId.toString(), eventType, payload));
    }

    /** What a gateway callback publishes: one event from the order and one from the payment transaction. */
    private void publishPayment(Order order, String status) {
        publish("ORDER", order.getId(), "PAYMENT_SUCCEEDED",
                Map.of("orderId", order.getId(), "userId", userId, "totalPrice", 1000));
        UUID paymentId = UUID.randomUUID();
        publish("PAYMENT", paymentId, "PAYMENT_STATUS_CHANGED",
                Map.of("paymentId", paymentId, "orderId", order.getId(), "userId", userId, "status", status));
    }

    private void publishOrderStatus(Order order, String oldStatus, String status, String paymentStatus) {
        Map<String, Object> payload = new HashMap<>(Map.of("orderId", order.getId(), "userId", userId,
                "status", status, "paymentStatus", paymentStatus));
        if (oldStatus != null) {
            payload.put("oldStatus", oldStatus);
        }
        publish("ORDER", order.getId(), "ORDER_STATUS_CHANGED", payload);
    }

    private List<Notification> bell() {
        relay.relayOutboxMessages();
        return notifications.findByUserIdOrderByCreatedAtDesc(userId);
    }

    @ParameterizedTest
    @EnumSource(Delivery.class)
    @DisplayName("one payment gives exactly one notification, which opens the order")
    void paymentNotifiesOnce(Delivery delivery) {
        use(delivery);
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        publishPayment(order, "PAID");

        assertThat(bell()).singleElement().satisfies(n -> {
            assertThat(n.getType()).isEqualTo("PAYMENT_SUCCESS");
            assertThat(n.getReferenceType()).isEqualTo("ORDER");
            assertThat(n.getReferenceId()).isEqualTo(order.getId());
            assertThat(n.getMessage()).contains(order.getOrderCode());
        });
        // Announcing the notification itself must not create another one.
        assertThat(bell()).hasSize(1);
        assertThat(outboxRows.findAll()).allMatch(row -> "PROCESSED".equals(row.getStatus()));
    }

    @Test
    @DisplayName("a repeated payment event does not notify again")
    void repeatedPaymentEvent() {
        use(Delivery.KAFKA_OFF);
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        publishPayment(order, "PAID");
        publishPayment(order, "SUCCESS");
        assertThat(bell()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED", "CANCELLED", "SOMETHING_NEW"})
    @DisplayName("a payment that did not succeed is not announced as a success")
    void unsuccessfulPayment(String status) {
        use(Delivery.KAFKA_OFF);
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        publish("PAYMENT", UUID.randomUUID(), "PAYMENT_STATUS_CHANGED",
                Map.of("orderId", order.getId(), "userId", userId, "status", status));
        assertThat(bell()).isEmpty();
    }

    @Test
    @DisplayName("money that arrives for a cancelled order is announced as a pending refund, not as a success")
    void paymentForCancelledOrder() {
        use(Delivery.KAFKA_OFF);
        Order order = order(OrderStatus.CANCELLED, PaymentStatus.CANCELLED);
        publish("PAYMENT", UUID.randomUUID(), "PAYMENT_STATUS_CHANGED",
                Map.of("orderId", order.getId(), "userId", userId, "status", "PAID"));
        assertThat(bell()).singleElement().satisfies(n -> {
            assertThat(n.getType()).isEqualTo("PAYMENT_FOR_CLOSED_ORDER");
            assertThat(n.getMessage()).contains("hoàn tiền");
        });
    }

    @ParameterizedTest
    @CsvSource({
            "PENDING,   CONFIRMED, ORDER_CONFIRMED",
            "READY,     SHIPPED,   ORDER_SHIPPED",
            "SHIPPED,   DELIVERED, ORDER_DELIVERED",
            "READY,     COMPLETED, ORDER_DELIVERED",
            "CONFIRMED, CANCELLED, ORDER_CANCELLED"
    })
    @DisplayName("the customer hears about confirmed, shipping, delivered and cancelled orders")
    void orderStatus(String from, String to, String expectedType) {
        use(Delivery.KAFKA_OFF);
        Order order = order(OrderStatus.valueOf(to), PaymentStatus.PENDING);
        publishOrderStatus(order, from, to, "PENDING");
        assertThat(bell()).singleElement().satisfies(n -> {
            assertThat(n.getType()).isEqualTo(expectedType);
            assertThat(n.getReferenceId()).isEqualTo(order.getId());
            assertThat(n.getMessage()).doesNotContain("hoàn tiền");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROCESSING", "PRINTING", "READY", "REFUNDED"})
    @DisplayName("internal workshop steps stay silent")
    void silentStatuses(String status) {
        use(Delivery.KAFKA_OFF);
        publishOrderStatus(order(OrderStatus.valueOf(status), PaymentStatus.PAID), "CONFIRMED", status, "PAID");
        assertThat(bell()).isEmpty();
    }

    @Test
    @DisplayName("cancelling a paid order tells the customer about the refund")
    void cancelledPaidOrder() {
        use(Delivery.KAFKA_OFF);
        publishOrderStatus(order(OrderStatus.CANCELLED, PaymentStatus.PAID), "CONFIRMED", "CANCELLED", "PAID");
        assertThat(bell()).singleElement().satisfies(n -> assertThat(n.getMessage()).contains("hoàn tiền"));
    }

    @Test
    @DisplayName("editing the delivery address of a confirmed order does not announce a confirmation")
    void unchangedStatus() {
        use(Delivery.KAFKA_OFF);
        publishOrderStatus(order(OrderStatus.CONFIRMED, PaymentStatus.PAID), "CONFIRMED", "CONFIRMED", "PAID");
        assertThat(bell()).isEmpty();
        verify(sse).dispatch(any());
    }

    @Test
    @DisplayName("a send that timed out but still reaches the broker later is not delivered twice")
    void lateKafkaDelivery() throws Exception {
        use(Delivery.KAFKA_DOWN);
        UUID versionId = UUID.randomUUID();
        publish("MODEL_VERSION", versionId, "MODEL_APPROVAL_REQUIRED", Map.of("userId", userId));
        assertThat(bell()).hasSize(1);

        UUID eventId = outboxRows.findAll().stream()
                .filter(row -> "MODEL_APPROVAL_REQUIRED".equals(row.getEventType())).findFirst().orElseThrow().getId();
        consumer.consumeEvent(objectMapper.writeValueAsString(RealTimeEvent.builder().eventId(eventId)
                .type("MODEL_APPROVAL_REQUIRED").resourceId(versionId.toString()).targetUserId(userId).build()));
        assertThat(notifications.findByUserIdOrderByCreatedAtDesc(userId)).hasSize(1);
    }

    @Test
    @DisplayName("a failed delivery does not block the batch, and its retry does not notify twice")
    void failedDeliveryIsRetriedSafely() {
        use(Delivery.KAFKA_OFF);
        Order good = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        doThrow(new RuntimeException("sse")).doNothing().when(sse).dispatch(any());
        publishOrderStatus(order(OrderStatus.SHIPPED, PaymentStatus.PAID), "READY", "SHIPPED", "PAID");
        publishPayment(good, "PAID");
        assertThat(bell()).extracting(Notification::getType).containsExactlyInAnyOrder("ORDER_SHIPPED", "PAYMENT_SUCCESS");
        // The failed event is retried and still notifies only once.
        assertThat(bell()).hasSize(2);
        verify(kafka, never()).publish(any(), any());
    }
}
