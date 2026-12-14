package com.anything_but_dotnet.copilot.controllers;

import com.anything_but_dotnet.copilot.config.SecurityConfig;
import com.anything_but_dotnet.copilot.dto.Citation;
import com.anything_but_dotnet.copilot.dto.auth.AccessTokenPayload;
import com.anything_but_dotnet.copilot.dto.auth.RefreshTokenPayload;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardCommonDto.PageResponse;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardEscalationDto.EscalationDetail;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardEscalationDto.EscalationItem;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardEscalationDto.EscalationStatusHistoryItem;
import com.anything_but_dotnet.copilot.exception.DashboardExceptionHandler;
import com.anything_but_dotnet.copilot.model.ChatChannel;
import com.anything_but_dotnet.copilot.model.DashboardOperatorAuthority;
import com.anything_but_dotnet.copilot.model.DashboardOperatorStatus;
import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.anything_but_dotnet.copilot.model.QuestionOutcomeReasonCode;
import com.anything_but_dotnet.copilot.security.AuthFilter;
import com.anything_but_dotnet.copilot.security.JwtService;
import com.anything_but_dotnet.copilot.service.DashboardOperatorService;
import com.anything_but_dotnet.copilot.service.DashboardService;
import com.anything_but_dotnet.copilot.service.EscalationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** SCRUM-82: real JWT filter and HTTP authorization; service data is synthetic. */
@WebMvcTest(DashboardController.class)
@Import({SecurityConfig.class, AuthFilter.class, DashboardExceptionHandler.class, JwtService.class})
class EscalationAccessControlTest {
    private static final String BASE = "/api/v1/dash/escalations";
    private static final UUID ID = UUID.fromString("89bc5fb1-85b7-4e1b-8255-7999e0dfc382");
    private static final UUID RESOLUTION_ID = UUID.fromString("37b20dfc-1fe7-487b-a16c-b41dcab2538f");
    private static final UUID EXPERT_ID = UUID.fromString("88c1caf7-4aee-4d76-b17b-cef76d609138");
    private static final UUID HISTORY_ID = UUID.fromString("463beb83-5c1e-42e2-ae0a-508cbce36ff0");
    private static final String QUERY_ID = "scrum82-private-query";
    private static final String EMAIL = "private-employee@example.test";
    private static final String QUESTION = "SCRUM82_PRIVATE_QUESTION";
    private static final String RESOLUTION = "SCRUM82_PRIVATE_RESOLUTION";
    private static final String SOURCE_TITLE = "SCRUM82_PRIVATE_SOURCE";
    private static final String SOURCE_URL = "https://example.test/private/scrum82";
    private static final String DOCUMENT_ID = "scrum82-private-doc";
    private static final String CHUNK_ID = "2a0e2762-9b57-4405-844b-807b22b1c803";
    private static final Instant NOW = Instant.parse("2026-11-23T10:15:30Z");

    @TestConfiguration
    static class ClockTestConfig {
        @Bean Clock clock() { return Clock.systemUTC(); }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;
    @MockitoBean private UserDetailsService userDetailsService;
    @MockitoBean private DashboardOperatorService operatorService;
    @MockitoBean private DashboardService dashboardService;
    @MockitoBean private EscalationService escalationService;

    @BeforeEach
    void preparePrivateRecords() {
        // Stub every endpoint with non-empty private data: an accidental access
        // grant cannot appear safe merely because a mock returned null.
        var item = new EscalationItem(ID, QUERY_ID, EMAIL, QUESTION,
                EscalationStatus.RESOLVED, RESOLUTION_ID, RESOLUTION, NOW, EXPERT_ID,
                ChatChannel.SLACK, QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.31,
                NOW, NOW, NOW);
        var detail = new EscalationDetail(ID, QUERY_ID, EMAIL, QUESTION,
                List.of(new Citation(SOURCE_TITLE, SOURCE_URL, DOCUMENT_ID, CHUNK_ID, 0.42)),
                EscalationStatus.RESOLVED, RESOLUTION_ID, RESOLUTION, NOW, EXPERT_ID,
                ChatChannel.SLACK, QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.31,
                NOW, NOW, NOW,
                List.of(new EscalationStatusHistoryItem(HISTORY_ID, EscalationStatus.IN_PROGRESS,
                        EscalationStatus.RESOLVED, EXPERT_ID, NOW)));
        when(escalationService.getEscalations(eq(0), eq(20), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(new PageResponse<>(List.of(item), 0, 20, 1L, 1));
        when(escalationService.getEscalationById(ID)).thenReturn(detail);
        when(escalationService.updateStatus(eq(ID), eq(EscalationStatus.IN_PROGRESS), anyString()))
                .thenReturn(item);
        when(escalationService.saveResponse(eq(ID), eq("test response"), eq(EscalationStatus.RESOLVED), anyString()))
                .thenReturn(detail);
    }

    @ParameterizedTest(name = "{0} may read escalation queue and context")
    @EnumSource(value = DashboardOperatorAuthority.class, names = {"ESCALATIONS"})
    void authorizedCallerReadsPrivateContext(DashboardOperatorAuthority authority) throws Exception {
        String bearer = token(DashboardOperatorStatus.ACTIVE, authority);
        mockMvc.perform(get(BASE).header("Authorization", "Bearer " + bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(ID.toString()))
                .andExpect(jsonPath("$.items[0].query_id").value(QUERY_ID))
                .andExpect(jsonPath("$.items[0].requester_email").value(EMAIL))
                .andExpect(jsonPath("$.items[0].question_text").value(QUESTION))
                .andExpect(jsonPath("$.items[0].resolution_text").value(RESOLUTION));
        mockMvc.perform(get(BASE + "/{id}", ID).header("Authorization", "Bearer " + bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ID.toString()))
                .andExpect(jsonPath("$.requester_email").value(EMAIL))
                .andExpect(jsonPath("$.question_text").value(QUESTION))
                .andExpect(jsonPath("$.resolution_text").value(RESOLUTION))
                .andExpect(jsonPath("$.source_references[0].title").value(SOURCE_TITLE))
                .andExpect(jsonPath("$.source_references[0].url").value(SOURCE_URL))
                .andExpect(jsonPath("$.source_references[0].document_id").value(DOCUMENT_ID))
                .andExpect(jsonPath("$.source_references[0].chunk_id").value(CHUNK_ID))
                .andExpect(jsonPath("$.status_history[0].id").value(HISTORY_ID.toString()));
        verify(escalationService).getEscalations(0, 20, null, null, null, null);
        verify(escalationService).getEscalationById(ID);
    }

    enum Caller {
        ANONYMOUS(401), MALFORMED_JWT(401), REFRESH_TOKEN(401),
        BLOCKED_EXPERT(403), BLOCKED_ADMIN(403), NO_AUTHORITY(403),
        LOGS_ONLY(403), METADATA_ONLY(403), USERS_ONLY(403), OPERATORS_ONLY(403), ANALYTICS_ONLY(403), PROMPTS_ONLY(403);
        final int expectedStatus;
        Caller(int expectedStatus) { this.expectedStatus = expectedStatus; }
    }

    enum Endpoint { LIST, DETAIL, UPDATE_STATUS, SAVE_RESPONSE }

    static Stream<Arguments> deniedCases() {
        return Arrays.stream(Caller.values()).flatMap(caller -> Arrays.stream(Endpoint.values())
                .map(endpoint -> Arguments.of(caller, endpoint)));
    }

    @ParameterizedTest(name = "{0} denied on {1} without private context")
    @MethodSource("deniedCases")
    void unauthorizedCallerCannotReadOrMutateEscalation(Caller caller, Endpoint endpoint) throws Exception {
        var request = switch (endpoint) {
            case LIST -> get(BASE);
            case DETAIL -> get(BASE + "/{id}", ID);
            case UPDATE_STATUS -> patch(BASE + "/{id}/status", ID)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"IN_PROGRESS\"}");
            case SAVE_RESPONSE -> put(BASE + "/{id}/response", ID)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"resolution_text\":\"test response\",\"status\":\"RESOLVED\"}");
        };
        authenticate(request, caller);
        ResultActions result = mockMvc.perform(request)
                .andExpect(status().is(caller.expectedStatus))
                .andExpect(jsonPath("$.error_code").value(caller.expectedStatus == 401 ? "UNAUTHORIZED" : "FORBIDDEN"));
        // Check both field names and unique fixture values, at any nesting depth.
        for (String field : List.of("items", "query_id", "requester_email", "question_text",
                "source_references", "resolution_text", "resolution_id", "status_history",
                "resolved_by_operator_id", "document_id", "chunk_id")) {
            result.andExpect(content().string(not(containsString("\"" + field + "\""))));
        }
        for (String secret : List.of(ID.toString(), QUERY_ID, EMAIL, QUESTION, RESOLUTION,
                SOURCE_TITLE, SOURCE_URL, DOCUMENT_ID, CHUNK_ID, RESOLUTION_ID.toString(),
                EXPERT_ID.toString(), HISTORY_ID.toString())) {
            result.andExpect(content().string(not(containsString(secret))));
        }
        // Authorization must reject before even loading or modifying the record.
        verifyNoInteractions(escalationService);
    }

    private String token(DashboardOperatorStatus status, DashboardOperatorAuthority... authorities) {
        return jwtService.generateAccessToken(new AccessTokenPayload(
                "operator@example.test", status, List.of(authorities)));
    }

    private void authenticate(MockHttpServletRequestBuilder request, Caller caller) {
        String bearer = switch (caller) {
            case ANONYMOUS -> null;
            case MALFORMED_JWT -> "invalid.jwt.token";
            case REFRESH_TOKEN -> jwtService.generateRefreshToken(new RefreshTokenPayload("operator@example.test"));
            case BLOCKED_EXPERT -> token(DashboardOperatorStatus.BLOCKED, DashboardOperatorAuthority.ESCALATIONS);
            case BLOCKED_ADMIN -> token(DashboardOperatorStatus.BLOCKED, DashboardOperatorAuthority.OPERATORS);
            case NO_AUTHORITY -> token(DashboardOperatorStatus.ACTIVE);
            case LOGS_ONLY -> token(DashboardOperatorStatus.ACTIVE, DashboardOperatorAuthority.LOGS);
            case METADATA_ONLY -> token(DashboardOperatorStatus.ACTIVE, DashboardOperatorAuthority.METADATA);
            case USERS_ONLY -> token(DashboardOperatorStatus.ACTIVE, DashboardOperatorAuthority.USERS);
            case OPERATORS_ONLY -> token(DashboardOperatorStatus.ACTIVE, DashboardOperatorAuthority.OPERATORS);
            case ANALYTICS_ONLY -> token(DashboardOperatorStatus.ACTIVE, DashboardOperatorAuthority.ANALYTICS);
            case PROMPTS_ONLY -> token(DashboardOperatorStatus.ACTIVE, DashboardOperatorAuthority.PROMPTS);
        };
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
    }
}
