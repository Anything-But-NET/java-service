package com.anything_but_dotnet.copilot.dto;

import com.anything_but_dotnet.copilot.entity.Escalation;
import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

public record UserEscalationItem(
        @NotNull
        @JsonProperty("id")
        UUID id,

        @NotBlank
        @JsonProperty("query_id")
        String queryId,

        @NotBlank
        @JsonProperty("question_text")
        String questionText,

        @NotNull
        @JsonProperty("status")
        EscalationStatus status,

        @JsonProperty("resolution_text")
        String resolutionText,

        @NotNull
        @JsonProperty("created_at")
        Instant createdAt,

        @NotNull
        @JsonProperty("updated_at")
        Instant updatedAt,

        @JsonProperty("resolved_at")
        Instant resolvedAt
) {
    public static UserEscalationItem from(Escalation escalation) {
        return new UserEscalationItem(
                escalation.getId(),
                escalation.getQueryId(),
                escalation.getQuestionText(),
                escalation.getStatus(),
                escalation.getResolutionText(),
                escalation.getCreatedAt(),
                escalation.getUpdatedAt(),
                escalation.getResolvedAt()
        );
    }
}
