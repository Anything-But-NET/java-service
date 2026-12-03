package com.anything_but_dotnet.copilot.producer;

import com.anything_but_dotnet.copilot.dto.EscalationStatusChangedEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class EscalationStatusKafkaPublisher {

    private static final Logger logger = LoggerFactory.getLogger(EscalationStatusKafkaPublisher.class);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper kafkaObjectMapper;
    private final String topic;

    public EscalationStatusKafkaPublisher(
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            @Value("${app.kafka.topics.escalation-status:copilot.escalations.status.v1}") String topic
    ) {
        this.kafkaTemplate = kafkaTemplate;
        this.kafkaObjectMapper = objectMapper.copy()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.topic = topic;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onEscalationStatusChanged(EscalationStatusChangedEvent event) {
        try {
            String payload = kafkaObjectMapper.writeValueAsString(event);
            kafkaTemplate.send(topic, event.queryId(), payload)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            logger.error(
                                    "Failed to publish escalation status event to topic={} escalation_id={} query_id={} previous_status={} status={}",
                                    topic,
                                    event.escalationId(),
                                    event.queryId(),
                                    event.previousStatus(),
                                    event.status(),
                                    ex
                            );
                        } else {
                            logger.debug(
                                    "Published escalation status event to topic={} escalation_id={} query_id={} previous_status={} status={}",
                                    topic,
                                    event.escalationId(),
                                    event.queryId(),
                                    event.previousStatus(),
                                    event.status()
                            );
                        }
                    });
        } catch (Exception ex) {
            logger.error(
                    "Failed to serialize or send escalation status event to topic={} escalation_id={} query_id={} previous_status={} status={}",
                    topic,
                    event.escalationId(),
                    event.queryId(),
                    event.previousStatus(),
                    event.status(),
                    ex
            );
        }
    }
}
