package com.memento3d.shared.event.infrastructure.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memento3d.notification.service.EventNotificationService;
import com.memento3d.shared.event.domain.model.ProcessedEvent;
import com.memento3d.shared.event.infrastructure.persistence.repository.ProcessedEventRepository;
import com.memento3d.shared.event.infrastructure.sse.SseEmitterManager;
import com.memento3d.shared.event.model.RealTimeEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Component
@RequiredArgsConstructor
@Slf4j
public class KafkaEventConsumer {

    private final ProcessedEventRepository processedEventRepository;
    private final SseEmitterManager sseEmitterManager;
    private final EventNotificationService eventNotificationService;
    private final ObjectMapper objectMapper;

    @Value("${spring.kafka.consumer.group-id:memento3d-backend-group}")
    private String consumerGroupId;

    @KafkaListener(
            topics = {
                    "${app.kafka.topics.reconstruction:memento3d.reconstruction}",
                    "${app.kafka.topics.orders:memento3d.orders}",
                    "${app.kafka.topics.payments:memento3d.payments}",
                    "${app.kafka.topics.printjobs:memento3d.printjobs}",
                    "${app.kafka.topics.quality:memento3d.quality}",
                    "${app.kafka.topics.notifications:memento3d.notifications}"
            },
            groupId = "${spring.kafka.consumer.group-id:memento3d-backend-group}",
            autoStartup = "${app.kafka.enabled:true}"
    )
    @Transactional
    public void consumeEvent(String message) {
        try {
            RealTimeEvent event = objectMapper.readValue(message, RealTimeEvent.class);
            if (event.getEventId() == null) {
                log.warn("Received Kafka event with null eventId, skipping");
                return;
            }

            String eventIdStr = event.getEventId().toString();

            // Idempotency check: deduplicate event by eventId
            if (processedEventRepository.existsById(eventIdStr)) {
                log.debug("Event {} already processed by consumer group {}, skipping duplicate", eventIdStr, consumerGroupId);
                return;
            }

            // Mark as processed
            processedEventRepository.save(ProcessedEvent.builder()
                    .eventId(eventIdStr)
                    .consumerGroup(consumerGroupId)
                    .processedAt(Instant.now())
                    .build());

            log.info("Kafka consumer processed event: id={}, type={}, resource={}/{}",
                    eventIdStr, event.getType(), event.getResourceType(), event.getResourceId());

            // 1. Save the bell notification first: if that fails, the message is redelivered and SSE is not sent twice
            eventNotificationService.createFor(event);

            // 2. Dispatch event to SSE clients via gateway
            sseEmitterManager.dispatch(event);

        } catch (Exception e) {
            log.error("Failed to process Kafka message: {}", e.getMessage(), e);
            throw new RuntimeException("Error processing Kafka event", e);
        }
    }
}
