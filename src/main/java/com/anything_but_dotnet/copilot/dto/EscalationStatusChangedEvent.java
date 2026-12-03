package com.anything_but_dotnet.copilot.dto;

import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record EscalationStatusChangedEvent(
        @JsonProperty("escalation_id")
        UUID escalationId,

        @JsonProperty("query_id")
        String queryId,

        @JsonProperty("previous_status")
        EscalationStatus previousStatus,

        @JsonProperty("status")
        EscalationStatus status,

        @JsonProperty("resolution_text")
        String resolutionText,

        @JsonProperty("requester_email")
        String requesterEmail,

        @JsonProperty("metadata")
        Map<String, Object> metadata,

        @JsonProperty("occurred_at")
        Instant occurredAt
) {
}
