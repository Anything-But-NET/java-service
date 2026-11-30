package com.anything_but_dotnet.copilot.service.escalation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
        prefix = "app.escalation",
        name = "destination",
        havingValue = "database",
        matchIfMissing = true
)
public class DatabaseQueueEscalationDestination implements EscalationDestination {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseQueueEscalationDestination.class);

    @Override
    public void deliver(EscalationRecordContext context) {
        logger.info(
                "Recorded escalation {} for query_id={} in database queue (citations={})",
                context.escalationId(),
                context.queryId(),
                context.sourceReferences().size()
        );
    }
}
