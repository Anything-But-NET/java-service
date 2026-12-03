package com.anything_but_dotnet.copilot.controllers;

import com.anything_but_dotnet.copilot.config.SecurityConfig;
import com.anything_but_dotnet.copilot.dto.Citation;
import com.anything_but_dotnet.copilot.dto.UserEscalationItem;
import com.anything_but_dotnet.copilot.dto.UserQuestionRequest;
import com.anything_but_dotnet.copilot.dto.UserQuestionResponse;
import com.anything_but_dotnet.copilot.dto.EscalationResponse;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardCommonDto.PageResponse;
import com.anything_but_dotnet.copilot.exception.GatewayExceptionHandler;
import com.anything_but_dotnet.copilot.exception.RagGenerationException;
import com.anything_but_dotnet.copilot.exception.NotFoundException;
import com.anything_but_dotnet.copilot.exception.EscalationDraftExpiredException;
import com.anything_but_dotnet.copilot.model.ErrorCategory;
import com.anything_but_dotnet.copilot.model.QuestionStatus;
import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.anything_but_dotnet.copilot.security.JwtService;
import com.anything_but_dotnet.copilot.service.RagGenerationOrchestrator;
import com.anything_but_dotnet.copilot.service.EscalationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(GenerationController.class)
@Import({SecurityConfig.class, GatewayExceptionHandler.class})
class GenerationControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RagGenerationOrchestrator ragGenerationOrchestrator;

    @MockitoBean
    private EscalationService escalationService;

    @MockitoBean
    private JwtService jwtService;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @Test
    void shouldReturn200WhenQuestionProcessedSuccessfully() throws Exception {
        UserQuestionResponse mockResponse = new UserQuestionResponse(
                "req-123",
                QuestionStatus.ANSWERED,
                "To get internet compensation, submit the reimbursement form on SharePoint.",
                List.of(new Citation(
                        "IT Compensation Guidelines",
                        "https://company.sharepoint.com/docs/it-comp",
                        "doc-456",
                        "123e4567-e89b-12d3-a456-426614174000",
                        0.95
                ))
        );

        when(ragGenerationOrchestrator.generateUserQuestions(any(UserQuestionRequest.class)))
                .thenReturn(mockResponse);

        mockMvc.perform(post("/api/v1/chat/question")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query_id": "req-123",
                                  "channel": "teams",
                                  "user_email": "oleh.pona@company.com",
                                  "query": "How to get internet compensation?"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.query_id").value("req-123"))
                .andExpect(jsonPath("$.status").value("ANSWERED"))
                .andExpect(jsonPath("$.reply_text").value("To get internet compensation, submit the reimbursement form on SharePoint."))
                .andExpect(jsonPath("$.citations[0].title").value("IT Compensation Guidelines"))
                .andExpect(jsonPath("$.citations[0].document_id").value("doc-456"))
                .andExpect(jsonPath("$.citations[0].chunk_id").value("123e4567-e89b-12d3-a456-426614174000"))
                .andExpect(jsonPath("$.citations[0].score").value(0.95));
    }

    @Test
    void shouldReturn400WithQueryIdWhenValidationFails() throws Exception {
        mockMvc.perform(post("/api/v1/chat/question")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query_id": "req-123",
                                  "channel": "teams",
                                  "user_email": "oleh.pona@company.com",
                                  "query": ""
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.query_id").value("req-123"))
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.user_message").value("Your question is empty or exceeds the maximum allowed length."));
    }

    @Test
    void shouldReturn400WithNullQueryIdWhenJsonMalformed() throws Exception {
        mockMvc.perform(post("/api/v1/chat/question")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{ malformed json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.query_id").isEmpty())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));
    }

    @Test
    void shouldReturn503WhenDownstreamRagUnavailable() throws Exception {
        when(ragGenerationOrchestrator.generateUserQuestions(any(UserQuestionRequest.class)))
                .thenThrow(new RagGenerationException("Vector DB down", ErrorCategory.VECTOR_DB_UNAVAILABLE));

        mockMvc.perform(post("/api/v1/chat/question")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query_id": "req-123",
                                  "channel": "slack",
                                  "user_email": "oleh.pona@company.com",
                                  "query": "How to get internet compensation?"
                                }
                                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.query_id").value("req-123"))
                .andExpect(jsonPath("$.error_code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.user_message").value("The knowledge assistant is temporarily unavailable. Please try again in a few minutes."));
    }

    @Test
    void shouldReturn500WhenInternalErrorOccurs() throws Exception {
        when(ragGenerationOrchestrator.generateUserQuestions(any(UserQuestionRequest.class)))
                .thenThrow(new RagGenerationException("Internal failure", ErrorCategory.INTERNAL_ERROR));

        mockMvc.perform(post("/api/v1/chat/question")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query_id": "req-123",
                                  "channel": "slack",
                                  "user_email": "oleh.pona@company.com",
                                  "query": "How to get internet compensation?"
                                }
                                """))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.query_id").value("req-123"))
                .andExpect(jsonPath("$.error_code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.user_message").value("An unexpected error occurred while processing your request."));
    }

    @Test
    void shouldCreateOrReturnEscalationIdempotentlyWithoutAuth() throws Exception {
        UUID escalationId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        Instant now = Instant.parse("2026-11-23T10:15:30Z");
        when(escalationService.createOrGet("req-123", null))
                .thenReturn(new EscalationResponse(escalationId, "req-123", EscalationStatus.PENDING, now, now));

        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query_id": "req-123"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escalation_id").value(escalationId.toString()))
                .andExpect(jsonPath("$.query_id").value("req-123"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.created_at").value("2026-11-23T10:15:30Z"))
                .andExpect(jsonPath("$.updated_at").value("2026-11-23T10:15:30Z"));
    }

    @Test
    void shouldForwardOptionalMetadataWhenCreatingEscalation() throws Exception {
        UUID escalationId = UUID.fromString("550e8400-e29b-41d4-a716-446655440010");
        Instant now = Instant.parse("2026-12-01T18:00:00Z");
        Map<String, Object> metadata = Map.of(
                "channel_id", "C012AB3CD",
                "message_ts", "1733076000.000100",
                "slack_user_id", "U012AB3CD"
        );
        when(escalationService.createOrGet("req-meta", metadata))
                .thenReturn(new EscalationResponse(escalationId, "req-meta", EscalationStatus.PENDING, now, now));

        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query_id": "req-meta",
                                  "metadata": {
                                    "channel_id": "C012AB3CD",
                                    "message_ts": "1733076000.000100",
                                    "slack_user_id": "U012AB3CD"
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escalation_id").value(escalationId.toString()))
                .andExpect(jsonPath("$.query_id").value("req-meta"))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void shouldReturn400WhenEscalationMetadataIsNotJsonObject() throws Exception {
        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query_id": "req-meta-bad",
                                  "metadata": "not-an-object"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));
    }

    @Test
    void shouldReturn404WhenEscalatingUnknownQueryId() throws Exception {
        when(escalationService.createOrGet("req-missing", null))
                .thenThrow(new NotFoundException("Question not found for the provided query_id."));

        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query_id": "req-missing"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.query_id").value("req-missing"))
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));
    }

    @Test
    void shouldReturn400WhenEscalationRequestInvalidOrFailedQuery() throws Exception {
        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query_id": ""}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));

        when(escalationService.createOrGet("req-failed", null))
                .thenThrow(new IllegalArgumentException("Cannot escalate a failed question request."));

        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query_id": "req-failed"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.query_id").value("req-failed"))
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.user_message").value("Cannot escalate a failed question request."));
    }

    @Test
    void shouldReturn410GoneWhenEscalationDraftHasExpired() throws Exception {
        when(escalationService.createOrGet("req-expired", null))
                .thenThrow(new EscalationDraftExpiredException(
                        "Escalation confirmation window (15m) has expired. Please ask your question again."
                ));

        mockMvc.perform(post("/api/v1/chat/escalations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query_id": "req-expired"}
                                """))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.query_id").value("req-expired"))
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.user_message").value(
                        "Escalation confirmation window (15m) has expired. Please ask your question again."
                ));
    }

    @Test
    void shouldReturnPaginatedUserEscalationsWithoutAuthUsingDefaultAndCustomParams() throws Exception {
        UUID esc1 = UUID.fromString("550e8400-e29b-41d4-a716-446655440001");
        UUID esc2 = UUID.fromString("550e8400-e29b-41d4-a716-446655440002");
        Instant created1 = Instant.parse("2026-12-01T18:00:00Z");
        Instant created2 = Instant.parse("2026-12-01T17:00:00Z");
        Instant resolved2 = Instant.parse("2026-12-01T17:30:00Z");

        when(escalationService.getUserEscalations("oleh.pona@company.com", 0, 20, null))
                .thenReturn(new PageResponse<>(
                        List.of(
                                new UserEscalationItem(
                                        esc1,
                                        "req-newest",
                                        "How do I request travel reimbursement?",
                                        EscalationStatus.PENDING,
                                        null,
                                        created1,
                                        created1,
                                        null
                                ),
                                new UserEscalationItem(
                                        esc2,
                                        "req-older",
                                        "How to get internet compensation?",
                                        EscalationStatus.RESOLVED,
                                        "Submit the reimbursement form on SharePoint.",
                                        created2,
                                        resolved2,
                                        resolved2
                                )
                        ),
                        0,
                        20,
                        2,
                        1
                ));

        mockMvc.perform(get("/api/v1/chat/escalations")
                        .param("requester_email", "oleh.pona@company.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total_elements").value(2))
                .andExpect(jsonPath("$.total_pages").value(1))
                .andExpect(jsonPath("$.items[0].id").value(esc1.toString()))
                .andExpect(jsonPath("$.items[0].query_id").value("req-newest"))
                .andExpect(jsonPath("$.items[0].question_text").value("How do I request travel reimbursement?"))
                .andExpect(jsonPath("$.items[0].status").value("PENDING"))
                .andExpect(jsonPath("$.items[0].resolution_text").isEmpty())
                .andExpect(jsonPath("$.items[0].created_at").value("2026-12-01T18:00:00Z"))
                .andExpect(jsonPath("$.items[0].updated_at").value("2026-12-01T18:00:00Z"))
                .andExpect(jsonPath("$.items[0].resolved_at").isEmpty())
                .andExpect(jsonPath("$.items[1].id").value(esc2.toString()))
                .andExpect(jsonPath("$.items[1].status").value("RESOLVED"))
                .andExpect(jsonPath("$.items[1].resolution_text").value("Submit the reimbursement form on SharePoint."))
                .andExpect(jsonPath("$.items[1].resolved_at").value("2026-12-01T17:30:00Z"));

        when(escalationService.getUserEscalations("oleh.pona@company.com", 1, 5, EscalationStatus.RESOLVED))
                .thenReturn(new PageResponse<>(List.of(), 1, 5, 5, 1));

        mockMvc.perform(get("/api/v1/chat/escalations")
                        .param("requester_email", "oleh.pona@company.com")
                        .param("page", "1")
                        .param("size", "5")
                        .param("status", "RESOLVED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.total_elements").value(5))
                .andExpect(jsonPath("$.total_pages").value(1));
    }

    @Test
    void shouldReturn400WhenUserEscalationsQueryParamsInvalid() throws Exception {
        mockMvc.perform(get("/api/v1/chat/escalations"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));

        mockMvc.perform(get("/api/v1/chat/escalations")
                        .param("requester_email", "oleh.pona@company.com")
                        .param("size", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));

        mockMvc.perform(get("/api/v1/chat/escalations")
                        .param("requester_email", "oleh.pona@company.com")
                        .param("status", "UNKNOWN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"));

        when(escalationService.getUserEscalations("oleh.pona@company.com", 0, 0, null))
                .thenThrow(new IllegalArgumentException("Query parameter 'size' must be between 1 and 100."));

        mockMvc.perform(get("/api/v1/chat/escalations")
                        .param("requester_email", "oleh.pona@company.com")
                        .param("size", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.user_message").value("Query parameter 'size' must be between 1 and 100."));
    }
}
