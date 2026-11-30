package com.anything_but_dotnet.copilot.service;

import com.anything_but_dotnet.copilot.config.EscalationProperties;
import com.anything_but_dotnet.copilot.dto.Citation;
import com.anything_but_dotnet.copilot.dto.EscalationResponse;
import com.anything_but_dotnet.copilot.dto.RagCitation;
import com.anything_but_dotnet.copilot.dto.RagRetrievalResponse;
import com.anything_but_dotnet.copilot.dto.UserQuestionRequest;
import com.anything_but_dotnet.copilot.dto.UserQuestionResponse;
import com.anything_but_dotnet.copilot.entity.Escalation;
import com.anything_but_dotnet.copilot.entity.EscalationDraft;
import com.anything_but_dotnet.copilot.entity.EscalationStatusHistory;
import com.anything_but_dotnet.copilot.entity.GenerationDiagnostics;
import com.anything_but_dotnet.copilot.exception.EscalationDraftExpiredException;
import com.anything_but_dotnet.copilot.exception.RagGenerationException;
import com.anything_but_dotnet.copilot.model.ChatChannel;
import com.anything_but_dotnet.copilot.model.ErrorCategory;
import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.anything_but_dotnet.copilot.model.GenerationOutcome;
import com.anything_but_dotnet.copilot.model.GenerationStatus;
import com.anything_but_dotnet.copilot.model.QuestionOutcomeReasonCode;
import com.anything_but_dotnet.copilot.model.QuestionStatus;
import com.anything_but_dotnet.copilot.repository.DashboardOperatorRepository;
import com.anything_but_dotnet.copilot.repository.EscalationDraftRepository;
import com.anything_but_dotnet.copilot.repository.EscalationRepository;
import com.anything_but_dotnet.copilot.repository.EscalationStatusHistoryRepository;
import com.anything_but_dotnet.copilot.repository.GenerationDiagnosticsRepository;
import com.anything_but_dotnet.copilot.service.escalation.DatabaseQueueEscalationDestination;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SCRUM-79: Verifies Core escalation policy invariants across the real
 * {@link RagGenerationOrchestrator}, {@link GenerationDiagnosticsService}, and
 * {@link EscalationService} backed by in-memory repository stubs and a controllable clock.
 */
class EscalationPolicyTest {

    private static final UUID PROMPT_VERSION_ID = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
    private static final String PRE_CONFIRMATION_ESCALATED_REPLY =
            "I couldn't find a confident answer in the knowledge base. Please confirm if you would like to send your question to an expert for review.";

    private MutableClock clock;
    private RagHttpClient ragHttpClient;
    private DocumentMetadataService documentMetadataService;
    private UsersService usersService;

    private Map<String, GenerationDiagnostics> diagnosticsStore;
    private Map<String, EscalationDraft> draftStore;
    private Map<String, Escalation> escalationStore;
    private List<EscalationStatusHistory> historyStore;

    private EscalationService escalationService;
    private RagGenerationOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-11-28T10:00:00Z"));
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        diagnosticsStore = new HashMap<>();
        draftStore = new HashMap<>();
        escalationStore = new HashMap<>();
        historyStore = new ArrayList<>();

        GenerationDiagnosticsRepository diagnosticsRepo = mock(GenerationDiagnosticsRepository.class);
        when(diagnosticsRepo.save(any(GenerationDiagnostics.class))).thenAnswer(inv -> {
            GenerationDiagnostics diag = inv.getArgument(0);
            diagnosticsStore.put(diag.getQueryId(), diag);
            return diag;
        });
        when(diagnosticsRepo.existsByQueryId(anyString())).thenAnswer(inv ->
                diagnosticsStore.containsKey(inv.getArgument(0))
        );
        when(diagnosticsRepo.findFirstByQueryId(anyString())).thenAnswer(inv ->
                Optional.ofNullable(diagnosticsStore.get(inv.getArgument(0)))
        );

        EscalationDraftRepository draftRepo = mock(EscalationDraftRepository.class);
        when(draftRepo.save(any(EscalationDraft.class))).thenAnswer(inv -> {
            EscalationDraft draft = inv.getArgument(0);
            draftStore.put(draft.getQueryId(), draft);
            return draft;
        });
        when(draftRepo.findByQueryIdAndExpiresAtAfter(anyString(), any(Instant.class))).thenAnswer(inv -> {
            EscalationDraft draft = draftStore.get(inv.getArgument(0));
            Instant now = inv.getArgument(1);
            if (draft != null && draft.getExpiresAt().isAfter(now)) {
                return Optional.of(draft);
            }
            return Optional.empty();
        });
        when(draftRepo.deleteExpired(any(Instant.class))).thenAnswer(inv -> {
            Instant now = inv.getArgument(0);
            int before = draftStore.size();
            draftStore.entrySet().removeIf(entry -> !entry.getValue().getExpiresAt().isAfter(now));
            return before - draftStore.size();
        });
        doAnswer(inv -> {
            EscalationDraft draft = inv.getArgument(0);
            draftStore.remove(draft.getQueryId());
            return null;
        }).when(draftRepo).delete(any(EscalationDraft.class));

        EscalationRepository escalationRepo = mock(EscalationRepository.class);
        when(escalationRepo.saveAndFlush(any(Escalation.class))).thenAnswer(inv -> {
            Escalation esc = inv.getArgument(0);
            escalationStore.put(esc.getQueryId(), esc);
            return esc;
        });
        when(escalationRepo.findByQueryId(anyString())).thenAnswer(inv ->
                Optional.ofNullable(escalationStore.get(inv.getArgument(0)))
        );

        EscalationStatusHistoryRepository historyRepo = mock(EscalationStatusHistoryRepository.class);
        when(historyRepo.save(any(EscalationStatusHistory.class))).thenAnswer(inv -> {
            EscalationStatusHistory entry = inv.getArgument(0);
            historyStore.add(entry);
            return entry;
        });

        DashboardOperatorRepository operatorRepo = mock(DashboardOperatorRepository.class);
        ragHttpClient = mock(RagHttpClient.class);
        documentMetadataService = mock(DocumentMetadataService.class);
        usersService = mock(UsersService.class);
        when(usersService.getUserGroups(anyString())).thenReturn(List.of("all-employees", "Engineering - Backend"));

        GenerationDiagnosticsService diagnosticsService = new GenerationDiagnosticsService(
                diagnosticsRepo, clock, objectMapper
        );
        escalationService = new EscalationService(
                escalationRepo,
                draftRepo,
                historyRepo,
                diagnosticsRepo,
                diagnosticsService,
                operatorRepo,
                clock,
                objectMapper,
                TransactionOperations.withoutTransaction(),
                EscalationProperties.defaults(),
                new DatabaseQueueEscalationDestination()
        );
        orchestrator = new RagGenerationOrchestrator(
                ragHttpClient,
                diagnosticsService,
                documentMetadataService,
                usersService,
                escalationService
        );
    }

    @Test
    void answerableGoldenSetCaseRoutesToAnsweredWithoutCreatingTicket() {
        String queryId = "scrum79-GS-021";
        List<RagCitation> ragCitations = List.of(
                new RagCitation("backend_deployment_pipeline_architecture.md", "123e4567-e89b-12d3-a456-426614174000", 0.94)
        );
        List<Citation> enrichedCitations = List.of(
                new Citation(
                        "[Eng] Backend Deployment Pipeline Architecture",
                        "https://company.sharepoint.com/docs/pipeline",
                        "backend_deployment_pipeline_architecture.md",
                        "123e4567-e89b-12d3-a456-426614174000",
                        0.94
                )
        );

        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                queryId,
                GenerationStatus.ANSWER_GENERATED,
                "Docker is used for containerization in the CI/CD pipeline.",
                0.91,
                PROMPT_VERSION_ID,
                ragCitations
        ));
        when(documentMetadataService.enrichCitations(ragCitations)).thenReturn(enrichedCitations);

        UserQuestionResponse response = orchestrator.generateUserQuestions(new UserQuestionRequest(
                queryId,
                ChatChannel.SLACK,
                "dev@company.com",
                "What tool is used for containerization in the CI/CD pipeline?"
        ));

        assertEquals(QuestionStatus.ANSWERED, response.status());
        assertEquals("Docker is used for containerization in the CI/CD pipeline.", response.replyText());
        assertEquals(enrichedCitations, response.citations());

        GenerationDiagnostics diag = diagnosticsStore.get(queryId);
        assertNotNull(diag);
        assertEquals(GenerationOutcome.ANSWERED, diag.getOutcome());
        assertNull(diag.getReasonCode());

        // Core currently stores a 15m draft for ANSWER_GENERATED (Follow-Up #3),
        // while never creating a persistent escalation ticket.
        assertTrue(draftStore.containsKey(queryId));
        assertTrue(escalationStore.isEmpty(), "Answerable query must not create a persistent escalation ticket.");
        assertTrue(historyStore.isEmpty());
    }

    @Test
    void emptyRetrievalAndLowConfidenceNeverCreateTicketBeforeUserConfirmation() {
        // Case 1: GS-011 (EMPTY_RETRIEVAL)
        String emptyQueryId = "scrum79-GS-011";
        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                emptyQueryId, GenerationStatus.EMPTY_RETRIEVAL, null, null, PROMPT_VERSION_ID, List.of()
        ));

        UserQuestionResponse emptyResp = orchestrator.generateUserQuestions(new UserQuestionRequest(
                emptyQueryId, ChatChannel.SLACK, "emp@company.com", "How to connect to the corporate VPN?"
        ));

        // Documented SCRUM-79 Defect #1: Core returns ESCALATED_TO_EXPERT status and ticket-created copy
        // pre-confirmation, while DB correctly persists SAFE_NO_ANSWER and 0 persistent tickets.
        assertEquals(QuestionStatus.ESCALATED_TO_EXPERT, emptyResp.status());
        assertEquals(PRE_CONFIRMATION_ESCALATED_REPLY, emptyResp.replyText());
        assertTrue(emptyResp.citations().isEmpty());
        assertEquals(GenerationOutcome.SAFE_NO_ANSWER, diagnosticsStore.get(emptyQueryId).getOutcome());
        assertEquals(QuestionOutcomeReasonCode.EMPTY_RETRIEVAL, diagnosticsStore.get(emptyQueryId).getReasonCode());
        assertTrue(draftStore.containsKey(emptyQueryId));
        assertEquals(clock.instant().plus(EscalationService.DRAFT_TTL), draftStore.get(emptyQueryId).getExpiresAt());
        assertTrue(escalationStore.isEmpty(), "EMPTY_RETRIEVAL must not create a ticket without confirmation.");

        // Case 2: LC-003 (LOW_CONFIDENCE)
        String lowConfQueryId = "scrum79-LC-003";
        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                lowConfQueryId, GenerationStatus.LOW_CONFIDENCE, null, 0.59, PROMPT_VERSION_ID, List.of()
        ));

        UserQuestionResponse lowConfResp = orchestrator.generateUserQuestions(new UserQuestionRequest(
                lowConfQueryId, ChatChannel.TEAMS, "emp@company.com", "Does staging use separate Helm values?"
        ));

        assertEquals(QuestionStatus.ESCALATED_TO_EXPERT, lowConfResp.status());
        assertEquals(PRE_CONFIRMATION_ESCALATED_REPLY, lowConfResp.replyText());
        assertTrue(lowConfResp.citations().isEmpty());
        assertEquals(GenerationOutcome.SAFE_NO_ANSWER, diagnosticsStore.get(lowConfQueryId).getOutcome());
        assertEquals(QuestionOutcomeReasonCode.LOW_CONFIDENCE, diagnosticsStore.get(lowConfQueryId).getReasonCode());
        assertTrue(draftStore.containsKey(lowConfQueryId));
        assertTrue(escalationStore.isEmpty(), "LOW_CONFIDENCE must not create a ticket without confirmation.");
        assertTrue(historyStore.isEmpty());
    }

    @Test
    void explicitUserConfirmationWithinTtlPromotesDraftToPendingTicketAndIsIdempotent() {
        String queryId = "scrum79-LC-confirm";
        List<RagCitation> ragCitations = List.of(
                new RagCitation("doc-partial", "987e6543-e21b-12d3-a456-426614174999", 0.55)
        );
        List<Citation> enrichedCitations = List.of(
                new Citation(
                        "Partial Guide",
                        "https://company.sharepoint.com/docs/partial",
                        "doc-partial",
                        "987e6543-e21b-12d3-a456-426614174999",
                        0.55
                )
        );

        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                queryId, GenerationStatus.LOW_CONFIDENCE, null, 0.55, PROMPT_VERSION_ID, ragCitations
        ));
        when(documentMetadataService.enrichCitations(ragCitations)).thenReturn(enrichedCitations);

        orchestrator.generateUserQuestions(new UserQuestionRequest(
                queryId, ChatChannel.SLACK, "emp@company.com", "How to request a new laptop?"
        ));

        // Before confirmation: SAFE_NO_ANSWER + draft exists + 0 escalations
        assertEquals(GenerationOutcome.SAFE_NO_ANSWER, diagnosticsStore.get(queryId).getOutcome());
        assertTrue(escalationStore.isEmpty());
        assertTrue(draftStore.containsKey(queryId));

        // User confirms 5 minutes later (within 15-minute TTL)
        clock.advance(Duration.ofMinutes(5));
        EscalationResponse firstConfirm = escalationService.createOrGet(queryId);

        assertNotNull(firstConfirm.escalationId());
        assertEquals(queryId, firstConfirm.queryId());
        assertEquals(EscalationStatus.PENDING, firstConfirm.status());

        // Draft deleted, ticket persisted with context, diagnostics transitioned to ESCALATED keeping reason_code
        assertFalse(draftStore.containsKey(queryId));
        Escalation persisted = escalationStore.get(queryId);
        assertNotNull(persisted);
        assertEquals(firstConfirm.escalationId(), persisted.getId());
        assertEquals("emp@company.com", persisted.getRequesterEmail());
        assertEquals("How to request a new laptop?", persisted.getQuestionText());
        assertTrue(persisted.getSourceReferences().contains("\"document_id\":\"doc-partial\""));

        assertEquals(GenerationOutcome.ESCALATED, diagnosticsStore.get(queryId).getOutcome());
        assertEquals(QuestionOutcomeReasonCode.LOW_CONFIDENCE, diagnosticsStore.get(queryId).getReasonCode());
        assertEquals(1, historyStore.size());
        assertNull(historyStore.getFirst().getFromStatus());
        assertEquals(EscalationStatus.PENDING, historyStore.getFirst().getToStatus());

        // Repeated confirmation (even after 15m TTL passes) returns the same ticket idempotently
        clock.advance(Duration.ofMinutes(20));
        EscalationResponse secondConfirm = escalationService.createOrGet(queryId);

        assertEquals(firstConfirm.escalationId(), secondConfirm.escalationId());
        assertEquals(1, escalationStore.size());
        assertEquals(1, historyStore.size());
    }

    @Test
    void expiredConfirmationAtExactTtlBoundaryLeavesSafeNoAnswerAndZeroTickets() {
        String queryId = "scrum79-GS-013";
        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                queryId, GenerationStatus.EMPTY_RETRIEVAL, null, null, PROMPT_VERSION_ID, List.of()
        ));

        orchestrator.generateUserQuestions(new UserQuestionRequest(
                queryId, ChatChannel.SLACK, "emp@company.com", "What is the process for requesting a new laptop?"
        ));

        // Exact 15m00s boundary (expires_at == now -> no longer strictly after now)
        clock.advance(EscalationService.DRAFT_TTL);

        assertThrows(EscalationDraftExpiredException.class, () -> escalationService.createOrGet(queryId));

        assertTrue(escalationStore.isEmpty(), "Expired draft at exact TTL boundary must never create a ticket.");
        assertTrue(historyStore.isEmpty());
        assertEquals(GenerationOutcome.SAFE_NO_ANSWER, diagnosticsStore.get(queryId).getOutcome());
        assertEquals(QuestionOutcomeReasonCode.EMPTY_RETRIEVAL, diagnosticsStore.get(queryId).getReasonCode());
    }

    @Test
    void declinedOrIgnoredEscalationNeverCreatesTicketAndPurgesDraftAfterTtl() {
        String queryId = "scrum79-GS-017";
        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                queryId, GenerationStatus.EMPTY_RETRIEVAL, null, null, PROMPT_VERSION_ID, List.of()
        ));

        orchestrator.generateUserQuestions(new UserQuestionRequest(
                queryId, ChatChannel.SLACK, "emp@company.com", "What are the guidelines for remote work during power outages?"
        ));

        // User declines or ignores the confirmation prompt (createOrGet is never invoked)
        clock.advance(Duration.ofMinutes(5));
        assertTrue(draftStore.containsKey(queryId));
        assertTrue(escalationStore.isEmpty(), "No ticket may exist while confirmation is never sent.");
        assertTrue(historyStore.isEmpty());
        assertEquals(GenerationOutcome.SAFE_NO_ANSWER, diagnosticsStore.get(queryId).getOutcome());

        // Once 15 minutes pass, scheduled draft purge removes the unused draft cleanly
        clock.advance(Duration.ofMinutes(10));
        escalationService.purgeExpiredDrafts();

        assertFalse(draftStore.containsKey(queryId));
        assertTrue(escalationStore.isEmpty());
        assertTrue(historyStore.isEmpty());
        assertEquals(GenerationOutcome.SAFE_NO_ANSWER, diagnosticsStore.get(queryId).getOutcome());
        assertEquals(QuestionOutcomeReasonCode.EMPTY_RETRIEVAL, diagnosticsStore.get(queryId).getReasonCode());
    }

    @Test
    void ragFailureSavesNoDraftAndRejectsEscalationAttempt() {
        String queryId = "scrum79-failure";
        when(ragHttpClient.generateAnswer(any())).thenThrow(
                new RagGenerationException("RAG timed out", ErrorCategory.RETRIEVAL_TIMEOUT)
        );

        RagGenerationException thrown = assertThrows(
                RagGenerationException.class,
                () -> orchestrator.generateUserQuestions(new UserQuestionRequest(
                        queryId, ChatChannel.SLACK, "emp@company.com", "How to connect to the corporate VPN?"
                ))
        );

        assertEquals(ErrorCategory.RETRIEVAL_TIMEOUT, thrown.getErrorCategory());
        assertEquals(GenerationOutcome.FAILURE, diagnosticsStore.get(queryId).getOutcome());
        assertFalse(draftStore.containsKey(queryId), "Failed query must not store an escalation draft.");

        assertThrows(IllegalArgumentException.class, () -> escalationService.createOrGet(queryId));
        assertTrue(escalationStore.isEmpty());
        assertTrue(historyStore.isEmpty());
    }

    @Test
    void documentsCurrentManualEscalationAllowedForAnsweredQuery() {
        // Documents SCRUM-79 Follow-Up #3: RagGenerationOrchestrator.isEscalatableStatus currently saves a
        // 15-minute draft for ANSWER_GENERATED, permitting manual ANSWERED -> ESCALATED transition.
        String queryId = "scrum79-GS-021-manual";
        when(ragHttpClient.generateAnswer(any())).thenReturn(new RagRetrievalResponse(
                queryId, GenerationStatus.ANSWER_GENERATED, "Docker", 0.92, PROMPT_VERSION_ID, List.of()
        ));

        UserQuestionResponse response = orchestrator.generateUserQuestions(new UserQuestionRequest(
                queryId, ChatChannel.SLACK, "dev@company.com", "What tool is used for containerization?"
        ));

        assertEquals(QuestionStatus.ANSWERED, response.status());
        assertEquals(GenerationOutcome.ANSWERED, diagnosticsStore.get(queryId).getOutcome());
        assertTrue(draftStore.containsKey(queryId));
        assertTrue(escalationStore.isEmpty());

        EscalationResponse escalated = escalationService.createOrGet(queryId);
        assertEquals(EscalationStatus.PENDING, escalated.status());
        assertEquals(GenerationOutcome.ESCALATED, diagnosticsStore.get(queryId).getOutcome());
        assertNull(diagnosticsStore.get(queryId).getReasonCode());
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration duration) {
            this.current = this.current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
