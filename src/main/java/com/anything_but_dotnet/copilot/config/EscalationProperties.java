package com.anything_but_dotnet.copilot.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "app.escalation")
public record EscalationProperties(
        @NotBlank @DefaultValue("database") String destination,
        @NotNull @DefaultValue("15m") Duration draftTtl
) {
    public static final Duration DEFAULT_DRAFT_TTL = Duration.ofMinutes(15);

    public static EscalationProperties defaults() {
        return new EscalationProperties("database", DEFAULT_DRAFT_TTL);
    }

    @AssertTrue(message = "app.escalation.draft-ttl must be positive")
    public boolean isDraftTtlPositive() {
        return draftTtl != null && !draftTtl.isNegative() && !draftTtl.isZero();
    }
}
