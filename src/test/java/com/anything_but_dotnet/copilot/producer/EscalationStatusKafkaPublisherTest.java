package com.anything_but_dotnet.copilot.producer;

import com.anything_but_dotnet.copilot.dto.EscalationStatusChangedEvent;
import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EscalationStatusKafkaPublisherTest {

    @SuppressWarnings("unchecked")
    @Test
    void publishesExpectedSnakeCaseJsonWithIso8601TimestampAndQueryIdKey() throws Exception {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        ObjectMapper objectMapper = new ObjectMapper();
        EscalationStatusKafkaPublisher publisher = new EscalationStatusKafkaPublisher(
                kafkaTemplate,
                objectMapper,
                "copilot.escalations.status.v1"
        );

        UUID escalationId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        EscalationStatusChangedEvent event = new EscalationStatusChangedEvent(
                escalationId,
                "req-123",
                EscalationStatus.PENDING,
                EscalationStatus.RESOLVED,
                "Submit the reimbursement form on SharePoint.",
                "oleh.pona@company.com",
                Map.of(
                        "channel_id", "C012AB3CD",
                        "message_ts", "1733076000.000100",
                        "slack_user_id", "U012AB3CD"
                ),
                Instant.parse("2026-12-01T18:00:00Z")
        );

        publisher.onEscalationStatusChanged(event);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(
                org.mockito.ArgumentMatchers.eq("copilot.escalations.status.v1"),
                org.mockito.ArgumentMatchers.eq("req-123"),
                payloadCaptor.capture()
        );

        JsonNode json = objectMapper.readTree(payloadCaptor.getValue());
        assertEquals(escalationId.toString(), json.get("escalation_id").asText());
        assertEquals("req-123", json.get("query_id").asText());
        assertEquals("PENDING", json.get("previous_status").asText());
        assertEquals("RESOLVED", json.get("status").asText());
        assertEquals("Submit the reimbursement form on SharePoint.", json.get("resolution_text").asText());
        assertEquals("oleh.pona@company.com", json.get("requester_email").asText());
        assertEquals("C012AB3CD", json.get("metadata").get("channel_id").asText());
        assertEquals("1733076000.000100", json.get("metadata").get("message_ts").asText());
        assertEquals("U012AB3CD", json.get("metadata").get("slack_user_id").asText());
        assertTrue(json.get("occurred_at").isTextual());
        assertEquals("2026-12-01T18:00:00Z", json.get("occurred_at").asText());
    }

    @SuppressWarnings("unchecked")
    @Test
    void supportsNullMetadataAndHandlesKafkaFailureGracefully() throws Exception {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("Kafka broker unavailable"));

        ObjectMapper objectMapper = new ObjectMapper();
        EscalationStatusKafkaPublisher publisher = new EscalationStatusKafkaPublisher(
                kafkaTemplate,
                objectMapper,
                "copilot.escalations.status.v1"
        );

        EscalationStatusChangedEvent event = new EscalationStatusChangedEvent(
                UUID.randomUUID(),
                "req-null-meta",
                EscalationStatus.PENDING,
                EscalationStatus.IN_PROGRESS,
                null,
                "user@company.com",
                null,
                Instant.parse("2026-12-01T18:00:00Z")
        );

        publisher.onEscalationStatusChanged(event);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(
                org.mockito.ArgumentMatchers.eq("copilot.escalations.status.v1"),
                org.mockito.ArgumentMatchers.eq("req-null-meta"),
                payloadCaptor.capture()
        );
        JsonNode json = objectMapper.readTree(payloadCaptor.getValue());
        assertTrue(json.get("resolution_text").isNull());
        assertTrue(json.get("metadata").isNull());
    }

    @SuppressWarnings("unchecked")
    @Test
    void transactionalEventListenerPublishesOnlyAfterCommitAndSkipsRollback() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(TxTestConfig.class)) {
            KafkaTemplate<String, String> kafkaTemplate = ctx.getBean(KafkaTemplate.class);
            TxEventEmitter emitter = ctx.getBean(TxEventEmitter.class);

            EscalationStatusChangedEvent event = new EscalationStatusChangedEvent(
                    UUID.randomUUID(),
                    "req-tx-1",
                    EscalationStatus.PENDING,
                    EscalationStatus.RESOLVED,
                    "Resolved text",
                    "user@company.com",
                    Map.of("channel_id", "C1"),
                    Instant.parse("2026-12-01T18:00:00Z")
            );

            assertThrows(IllegalStateException.class, () -> emitter.publishAndRollback(event));
            verify(kafkaTemplate, never()).send(anyString(), anyString(), anyString());

            emitter.publishAndCommit(event);
            verify(kafkaTemplate).send(
                    org.mockito.ArgumentMatchers.eq("copilot.escalations.status.v1"),
                    org.mockito.ArgumentMatchers.eq("req-tx-1"),
                    anyString()
            );
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class TxTestConfig {

        @SuppressWarnings("unchecked")
        @Bean
        KafkaTemplate<String, String> kafkaTemplate() {
            KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
            when(template.send(anyString(), anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            return template;
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                }
            };
        }

        @Bean
        EscalationStatusKafkaPublisher escalationStatusKafkaPublisher(
                KafkaTemplate<String, String> kafkaTemplate,
                ObjectMapper objectMapper
        ) {
            return new EscalationStatusKafkaPublisher(
                    kafkaTemplate,
                    objectMapper,
                    "copilot.escalations.status.v1"
            );
        }

        @Bean
        TxEventEmitter txEventEmitter(ApplicationEventPublisher eventPublisher) {
            return new TxEventEmitter(eventPublisher);
        }
    }

    static class TxEventEmitter {
        private final ApplicationEventPublisher eventPublisher;

        TxEventEmitter(ApplicationEventPublisher eventPublisher) {
            this.eventPublisher = eventPublisher;
        }

        @Transactional
        public void publishAndCommit(EscalationStatusChangedEvent event) {
            eventPublisher.publishEvent(event);
        }

        @Transactional
        public void publishAndRollback(EscalationStatusChangedEvent event) {
            eventPublisher.publishEvent(event);
            throw new IllegalStateException("Simulated DB failure");
        }
    }
}
