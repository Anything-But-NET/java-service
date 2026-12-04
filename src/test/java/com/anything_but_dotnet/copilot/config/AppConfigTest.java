package com.anything_but_dotnet.copilot.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AppConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(AppConfig.class)
            .withBean(KafkaTemplate.class, () -> mock(KafkaTemplate.class));

    @Test
    void registersEscalationPropertiesBeanWithDefaultTtl() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(EscalationProperties.class);
            assertThat(context.getBean(EscalationProperties.class).draftTtl())
                    .isEqualTo(Duration.ofMinutes(15));
        });
    }

    @Test
    void bindsCustomEscalationDraftTtl() {
        contextRunner
                .withPropertyValues("app.escalation.draft-ttl=30m")
                .run(context -> {
                    assertThat(context).hasSingleBean(EscalationProperties.class);
                    assertThat(context.getBean(EscalationProperties.class).draftTtl())
                            .isEqualTo(Duration.ofMinutes(30));
                });
    }
}
