package com.anything_but_dotnet.copilot.service.escalation;

import com.anything_but_dotnet.copilot.config.EscalationProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EscalationDestinationConfigTest {

    @Configuration
    @EnableConfigurationProperties(EscalationProperties.class)
    static class TestConfig {
    }

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class, DatabaseQueueEscalationDestination.class);

    @Test
    void registersDatabaseDestinationByDefaultWithDefaultProperties() {
        contextRunner.run(context -> {
            assertTrue(context.containsBean("databaseQueueEscalationDestination"));
            EscalationProperties props = context.getBean(EscalationProperties.class);
            assertEquals("database", props.destination());
            assertEquals(Duration.ofMinutes(15), props.draftTtl());
        });
    }

    @Test
    void bindsCustomDraftTtlAndSkipsDatabaseDestinationWhenAnotherDestinationConfigured() {
        contextRunner
                .withPropertyValues(
                        "app.escalation.destination=jira",
                        "app.escalation.draft-ttl=25m"
                )
                .run(context -> {
                    assertFalse(context.containsBean("databaseQueueEscalationDestination"));
                    EscalationProperties props = context.getBean(EscalationProperties.class);
                    assertEquals("jira", props.destination());
                    assertEquals(Duration.ofMinutes(25), props.draftTtl());
                });
    }
}
