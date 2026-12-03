package com.anything_but_dotnet.copilot.service;

import com.anything_but_dotnet.copilot.config.EscalationProperties;
import com.anything_but_dotnet.copilot.dto.Citation;
import com.anything_but_dotnet.copilot.dto.EscalationResponse;
import com.anything_but_dotnet.copilot.dto.EscalationStatusChangedEvent;
import com.anything_but_dotnet.copilot.dto.UserEscalationItem;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardCommonDto.PageResponse;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardEscalationDto.EscalationDetail;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardEscalationDto.EscalationItem;
import com.anything_but_dotnet.copilot.dto.dashboard.DashboardAnalyticsDto.EscalationAnalyticsResponse;
import com.anything_but_dotnet.copilot.entity.DashboardOperator;
import com.anything_but_dotnet.copilot.entity.Escalation;
import com.anything_but_dotnet.copilot.entity.EscalationDraft;
import com.anything_but_dotnet.copilot.entity.EscalationStatusHistory;
import com.anything_but_dotnet.copilot.entity.GenerationDiagnostics;
import com.anything_but_dotnet.copilot.exception.EscalationDraftExpiredException;
import com.anything_but_dotnet.copilot.exception.NotFoundException;
import com.anything_but_dotnet.copilot.model.ChatChannel;
import com.anything_but_dotnet.copilot.model.ErrorCategory;
import com.anything_but_dotnet.copilot.model.EscalationStatus;
import com.anything_but_dotnet.copilot.model.QuestionOutcomeReasonCode;
import com.anything_but_dotnet.copilot.repository.DashboardOperatorRepository;
import com.anything_but_dotnet.copilot.repository.EscalationDraftRepository;
import com.anything_but_dotnet.copilot.repository.EscalationRepository;
import com.anything_but_dotnet.copilot.repository.EscalationStatusHistoryRepository;
import com.anything_but_dotnet.copilot.repository.GenerationDiagnosticsRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EscalationServiceTest {

    private EscalationRepository escalationRepository;
    private EscalationDraftRepository draftRepository;
    private EscalationStatusHistoryRepository historyRepository;
    private GenerationDiagnosticsRepository diagnosticsRepository;
    private GenerationDiagnosticsService diagnosticsService;
    private DashboardOperatorRepository operatorRepository;
    private ApplicationEventPublisher eventPublisher;
    private EscalationService service;

    private final Instant fixedInstant = Instant.parse("2026-11-23T10:15:30Z");

    @BeforeEach
    void setUp() {
        escalationRepository = mock(EscalationRepository.class);
        draftRepository = mock(EscalationDraftRepository.class);
        historyRepository = mock(EscalationStatusHistoryRepository.class);
        diagnosticsRepository = mock(GenerationDiagnosticsRepository.class);
        diagnosticsService = mock(GenerationDiagnosticsService.class);
        operatorRepository = mock(DashboardOperatorRepository.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        Clock clock = Clock.fixed(fixedInstant, ZoneId.of("UTC"));
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        service = new EscalationService(
                escalationRepository,
                draftRepository,
                historyRepository,
                diagnosticsRepository,
                diagnosticsService,
                operatorRepository,
                clock,
                objectMapper,
                TransactionOperations.withoutTransaction(),
                EscalationProperties.defaults(),
                eventPublisher
        );
    }

    @Test
    void saveDraftStores15MinuteTtlAndSerializedCitationsAndPurgeDeletesExpired() {
        List<Citation> citations = List.of(new Citation(
                "IT Compensation Guidelines",
                "https://company.sharepoint.com/docs/it-comp",
                "doc-456",
                "123e4567-e89b-12d3-a456-426614174000",
                0.42
        ));

        service.saveDraft("req-draft", "oleh.pona@company.com", "How to get internet compensation?", citations);

        ArgumentCaptor<EscalationDraft> captor = ArgumentCaptor.forClass(EscalationDraft.class);
        verify(draftRepository).save(captor.capture());

        EscalationDraft saved = captor.getValue();
        assertEquals("req-draft", saved.getQueryId());
        assertEquals("oleh.pona@company.com", saved.getRequesterEmail());
        assertEquals("How to get internet compensation?", saved.getQuestionText());
        assertEquals(fixedInstant, saved.getCreatedAt());
        assertEquals(fixedInstant.plus(EscalationService.DRAFT_TTL), saved.getExpiresAt());
        assertTrue(saved.getSourceReferences().contains("\"document_id\":\"doc-456\""));

        when(draftRepository.deleteExpired(fixedInstant)).thenReturn(2);
        service.purgeExpiredDrafts();
        verify(draftRepository).deleteExpired(fixedInstant);
    }

    @Test
    void createOrGetPromotesActiveDraftRecordsHistoryMarksEscalatedAndDeletesDraft() {
        GenerationDiagnostics diag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-123", ChatChannel.SLACK,
                QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.31, 1200, null, fixedInstant.minusSeconds(10)
        );
        String refsJson = """
                [{"title":"Guide","url":"https://company.sharepoint.com/docs/1","document_id":"doc-1","chunk_id":"123e4567-e89b-12d3-a456-426614174000","score":0.42}]
                """.trim();
        EscalationDraft draft = new EscalationDraft(
                "req-123",
                "oleh.pona@company.com",
                "How to get internet compensation?",
                refsJson,
                fixedInstant.minusSeconds(10),
                fixedInstant.plusSeconds(890)
        );

        when(escalationRepository.findByQueryId("req-123")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-123")).thenReturn(Optional.of(diag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-123", fixedInstant)).thenReturn(Optional.of(draft));

        EscalationResponse response = service.createOrGet("req-123");

        assertNotNull(response.escalationId());
        assertEquals("req-123", response.queryId());
        assertEquals(EscalationStatus.PENDING, response.status());
        assertEquals(fixedInstant, response.createdAt());
        assertEquals(fixedInstant, response.updatedAt());

        ArgumentCaptor<Escalation> escCaptor = ArgumentCaptor.forClass(Escalation.class);
        verify(escalationRepository).saveAndFlush(escCaptor.capture());
        Escalation savedEsc = escCaptor.getValue();
        assertEquals(response.escalationId(), savedEsc.getId());
        assertEquals("oleh.pona@company.com", savedEsc.getRequesterEmail());
        assertEquals("How to get internet compensation?", savedEsc.getQuestionText());
        assertEquals(refsJson, savedEsc.getSourceReferences());
        assertEquals(EscalationStatus.PENDING, savedEsc.getStatus());

        ArgumentCaptor<EscalationStatusHistory> histCaptor = ArgumentCaptor.forClass(EscalationStatusHistory.class);
        verify(historyRepository).save(histCaptor.capture());
        EscalationStatusHistory savedHistory = histCaptor.getValue();
        assertEquals(response.escalationId(), savedHistory.getEscalationId());
        assertNull(savedHistory.getFromStatus());
        assertEquals(EscalationStatus.PENDING, savedHistory.getToStatus());
        assertNull(savedHistory.getChangedByOperatorId());
        assertEquals(fixedInstant, savedHistory.getChangedAt());

        verify(diagnosticsService).markEscalated("req-123");
        verify(draftRepository).delete(draft);
    }

    @Test
    void createOrGetIsIdempotentEvenAfterDraftWasDeleted() {
        UUID existingId = UUID.randomUUID();
        Escalation existing = Escalation.createPending(
                existingId,
                "req-dup",
                "oleh.pona@company.com",
                "How to get internet compensation?",
                "[]",
                fixedInstant.minusSeconds(60)
        );
        existing.transitionTo(EscalationStatus.IN_PROGRESS, fixedInstant.minusSeconds(30));

        when(escalationRepository.findByQueryId("req-dup")).thenReturn(Optional.of(existing));

        EscalationResponse response = service.createOrGet("req-dup");

        assertEquals(existingId, response.escalationId());
        assertEquals("req-dup", response.queryId());
        assertEquals(EscalationStatus.IN_PROGRESS, response.status());

        verify(draftRepository, never()).findByQueryIdAndExpiresAtAfter(any(), any());
        verify(diagnosticsService, never()).markEscalated(any());
        verify(escalationRepository, never()).saveAndFlush(any());
        verify(historyRepository, never()).save(any());
    }

    @Test
    void createOrGetRecoversIdempotentlyFromConcurrentInsertRaceCondition() {
        UUID existingId = UUID.randomUUID();
        Escalation winner = Escalation.createPending(
                existingId,
                "req-race",
                "oleh.pona@company.com",
                "How to get internet compensation?",
                "[]",
                fixedInstant
        );
        GenerationDiagnostics diag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-race", ChatChannel.SLACK,
                QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.31, 1000, null, fixedInstant.minusSeconds(10)
        );
        EscalationDraft draft = new EscalationDraft(
                "req-race",
                "oleh.pona@company.com",
                "How to get internet compensation?",
                "[]",
                fixedInstant.minusSeconds(10),
                fixedInstant.plusSeconds(890)
        );

        when(escalationRepository.findByQueryId("req-race"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        when(diagnosticsService.findByQueryId("req-race")).thenReturn(Optional.of(diag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-race", fixedInstant))
                .thenReturn(Optional.of(draft));
        when(escalationRepository.saveAndFlush(any(Escalation.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key violates uq_escalations_query_id"));

        EscalationResponse response = service.createOrGet("req-race");

        assertEquals(existingId, response.escalationId());
        assertEquals("req-race", response.queryId());
        assertEquals(EscalationStatus.PENDING, response.status());

        verify(historyRepository, never()).save(any());
        verify(diagnosticsService, never()).markEscalated(any());
        verify(draftRepository, never()).delete(any());
    }

    @Test
    void createOrGetRejectsBlankUnknownFailedOrExpiredDraftQueryId() {
        assertThrows(IllegalArgumentException.class, () -> service.createOrGet("   "));

        when(escalationRepository.findByQueryId("req-missing")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-missing")).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class, () -> service.createOrGet("req-missing"));

        GenerationDiagnostics failedDiag = GenerationDiagnostics.failure(
                UUID.randomUUID(), "req-failed", ChatChannel.SLACK,
                ErrorCategory.RETRIEVAL_TIMEOUT, 5000, null, fixedInstant.minusSeconds(10)
        );
        when(escalationRepository.findByQueryId("req-failed")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-failed")).thenReturn(Optional.of(failedDiag));
        assertThrows(IllegalArgumentException.class, () -> service.createOrGet("req-failed"));

        GenerationDiagnostics expiredDiag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-expired", ChatChannel.SLACK,
                QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.3, 900, null, fixedInstant.minusSeconds(1000)
        );
        when(escalationRepository.findByQueryId("req-expired")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-expired")).thenReturn(Optional.of(expiredDiag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-expired", fixedInstant)).thenReturn(Optional.empty());
        assertThrows(EscalationDraftExpiredException.class, () -> service.createOrGet("req-expired"));

        verify(escalationRepository, never()).saveAndFlush(any());
        verify(historyRepository, never()).save(any());
        verify(diagnosticsService, never()).markEscalated(any());
    }

    @Test
    void updateStatusTransitionsLifecycleSetsResolvedAtAndLogsOperatorHistory() {
        UUID escalationId = UUID.randomUUID();
        UUID operatorId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-life",
                "oleh.pona@company.com",
                "Question?",
                "[]",
                fixedInstant.minusSeconds(120)
        );

        DashboardOperator operator = mock(DashboardOperator.class);
        when(operator.getId()).thenReturn(operatorId);

        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));
        when(operatorRepository.findByEmail("expert@company.com")).thenReturn(Optional.of(operator));
        when(diagnosticsService.findByQueryId("req-life")).thenReturn(Optional.empty());

        EscalationItem inProgress = service.updateStatus(escalationId, EscalationStatus.IN_PROGRESS, "expert@company.com");
        assertEquals(EscalationStatus.IN_PROGRESS, inProgress.status());
        assertNull(inProgress.resolvedAt());
        assertNull(inProgress.resolutionId());

        EscalationItem resolved = service.updateStatus(escalationId, EscalationStatus.RESOLVED, "expert@company.com");
        assertEquals(EscalationStatus.RESOLVED, resolved.status());
        assertEquals(fixedInstant, resolved.resolvedAt());
        assertNotNull(resolved.resolutionId());
        UUID stableResolutionId = resolved.resolutionId();

        EscalationItem closed = service.updateStatus(escalationId, EscalationStatus.CLOSED, "expert@company.com");
        assertEquals(EscalationStatus.CLOSED, closed.status());
        assertEquals(fixedInstant, closed.resolvedAt());
        assertEquals(stableResolutionId, closed.resolutionId());

        ArgumentCaptor<EscalationStatusHistory> histCaptor = ArgumentCaptor.forClass(EscalationStatusHistory.class);
        verify(historyRepository, times(3)).save(histCaptor.capture());

        List<EscalationStatusHistory> entries = histCaptor.getAllValues();
        assertEquals(EscalationStatus.PENDING, entries.get(0).getFromStatus());
        assertEquals(EscalationStatus.IN_PROGRESS, entries.get(0).getToStatus());
        assertEquals(operatorId, entries.get(0).getChangedByOperatorId());

        assertEquals(EscalationStatus.IN_PROGRESS, entries.get(1).getFromStatus());
        assertEquals(EscalationStatus.RESOLVED, entries.get(1).getToStatus());

        assertEquals(EscalationStatus.RESOLVED, entries.get(2).getFromStatus());
        assertEquals(EscalationStatus.CLOSED, entries.get(2).getToStatus());
    }

    @Test
    void updateStatusIsIdempotentForSameStatusAndRejectsInvalidTransitions() {
        UUID escalationId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-state",
                "oleh.pona@company.com",
                "Question?",
                "[]",
                fixedInstant.minusSeconds(60)
        );
        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));
        when(diagnosticsService.findByQueryId("req-state")).thenReturn(Optional.empty());

        EscalationItem same = service.updateStatus(escalationId, EscalationStatus.PENDING, "expert@company.com");
        assertEquals(EscalationStatus.PENDING, same.status());
        verify(escalationRepository, never()).save(any());
        verify(historyRepository, never()).save(any());

        assertThrows(
                IllegalArgumentException.class,
                () -> service.updateStatus(escalationId, EscalationStatus.CLOSED, "expert@company.com")
        );

        service.updateStatus(escalationId, EscalationStatus.CANCELLED, "expert@company.com");
        assertThrows(
                IllegalArgumentException.class,
                () -> service.updateStatus(escalationId, EscalationStatus.IN_PROGRESS, "expert@company.com")
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void getEscalationsEnrichesWithDiagnosticsAndValidatesTimeRange() {
        assertThrows(
                IllegalArgumentException.class,
                () -> service.getEscalations(0, 20, fixedInstant, fixedInstant.minusSeconds(10), null, null)
        );

        UUID escalationId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-queue",
                "oleh.pona@company.com",
                "How to request VPN?",
                "[]",
                fixedInstant
        );
        GenerationDiagnostics diag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-queue", ChatChannel.TEAMS,
                QuestionOutcomeReasonCode.EMPTY_RETRIEVAL, 0.0, 800, null, fixedInstant
        );

        when(escalationRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(escalation)));
        when(diagnosticsRepository.findByQueryIdIn(List.of("req-queue")))
                .thenReturn(List.of(diag));

        PageResponse<EscalationItem> page = service.getEscalations(0, 20, null, null, EscalationStatus.PENDING, "req-queue");

        assertEquals(1, page.items().size());
        EscalationItem item = page.items().getFirst();
        assertEquals(escalationId, item.id());
        assertEquals("req-queue", item.queryId());
        assertEquals("oleh.pona@company.com", item.requesterEmail());
        assertEquals("How to request VPN?", item.questionText());
        assertEquals(EscalationStatus.PENDING, item.status());
        assertEquals(ChatChannel.TEAMS, item.channel());
        assertEquals(QuestionOutcomeReasonCode.EMPTY_RETRIEVAL, item.reasonCode());
        assertEquals(0.0, item.confidenceScore());
    }

    @Test
    void getEscalationByIdReturnsDetailWithSourceReferencesAndHistory() {
        UUID escalationId = UUID.randomUUID();
        String refsJson = """
                [{"title":"VPN Guide","url":"https://company.sharepoint.com/docs/vpn","document_id":"doc-vpn","chunk_id":"123e4567-e89b-12d3-a456-426614174000","score":0.39}]
                """.trim();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-det",
                "oleh.pona@company.com",
                "How to request VPN?",
                refsJson,
                fixedInstant
        );
        EscalationStatusHistory entry = new EscalationStatusHistory(
                UUID.randomUUID(), escalationId, null, EscalationStatus.PENDING, null, fixedInstant
        );

        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));
        when(diagnosticsService.findByQueryId("req-det")).thenReturn(Optional.empty());
        when(historyRepository.findByEscalationIdOrderByChangedAtAsc(escalationId)).thenReturn(List.of(entry));

        EscalationDetail detail = service.getEscalationById(escalationId);
        assertEquals(escalationId, detail.id());
        assertEquals("oleh.pona@company.com", detail.requesterEmail());
        assertEquals("How to request VPN?", detail.questionText());
        assertEquals(1, detail.sourceReferences().size());
        assertEquals("doc-vpn", detail.sourceReferences().getFirst().documentId());
        assertEquals(1, detail.statusHistory().size());
        assertEquals(EscalationStatus.PENDING, detail.statusHistory().getFirst().toStatus());

        UUID missingId = UUID.randomUUID();
        when(escalationRepository.findById(missingId)).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class, () -> service.getEscalationById(missingId));
    }

    @Test
    void saveResponsePersistsDraftResolvesWithHistoryAndUpdatesResolvedAnswer() {
        UUID escalationId = UUID.randomUUID();
        UUID operatorId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-answer",
                "oleh.pona@company.com",
                "How to request VPN?",
                "[]",
                fixedInstant.minusSeconds(120)
        );
        DashboardOperator operator = mock(DashboardOperator.class);
        when(operator.getId()).thenReturn(operatorId);

        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));
        when(operatorRepository.findByEmail("expert@company.com")).thenReturn(Optional.of(operator));
        when(diagnosticsService.findByQueryId("req-answer")).thenReturn(Optional.empty());
        when(historyRepository.findByEscalationIdOrderByChangedAtAsc(escalationId)).thenReturn(List.of());

        EscalationDetail draft = service.saveResponse(
                escalationId,
                "  Draft answer: open IT portal.  ",
                null,
                "expert@company.com"
        );
        assertEquals("Draft answer: open IT portal.", draft.resolutionText());
        assertEquals(EscalationStatus.PENDING, draft.status());
        assertEquals(operatorId, draft.resolvedByOperatorId());
        assertEquals(fixedInstant, draft.resolutionUpdatedAt());
        assertNull(draft.resolvedAt());
        assertNull(draft.resolutionId());
        verify(historyRepository, never()).save(any());

        EscalationDetail resolved = service.saveResponse(
                escalationId,
                "Open the IT portal and submit the VPN access form.",
                EscalationStatus.RESOLVED,
                "expert@company.com"
        );
        assertEquals("Open the IT portal and submit the VPN access form.", resolved.resolutionText());
        assertEquals(EscalationStatus.RESOLVED, resolved.status());
        assertEquals(fixedInstant, resolved.resolvedAt());
        assertNotNull(resolved.resolutionId());
        UUID stableResolutionId = resolved.resolutionId();

        ArgumentCaptor<EscalationStatusHistory> histCaptor = ArgumentCaptor.forClass(EscalationStatusHistory.class);
        verify(historyRepository, times(1)).save(histCaptor.capture());
        assertEquals(EscalationStatus.PENDING, histCaptor.getValue().getFromStatus());
        assertEquals(EscalationStatus.RESOLVED, histCaptor.getValue().getToStatus());
        assertEquals(operatorId, histCaptor.getValue().getChangedByOperatorId());

        EscalationDetail updatedResolved = service.saveResponse(
                escalationId,
                "Updated: submit the VPN access form and wait for IT approval.",
                EscalationStatus.RESOLVED,
                "expert@company.com"
        );
        assertEquals("Updated: submit the VPN access form and wait for IT approval.", updatedResolved.resolutionText());
        assertEquals(EscalationStatus.RESOLVED, updatedResolved.status());
        assertEquals(stableResolutionId, updatedResolved.resolutionId());
        verify(historyRepository, times(1)).save(any());
    }

    @Test
    void saveResponseRejectsBlankTextCancellingAndTerminalEscalations() {
        UUID escalationId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-invalid-answer",
                "oleh.pona@company.com",
                "Question?",
                "[]",
                fixedInstant.minusSeconds(60)
        );
        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));

        assertThrows(
                IllegalArgumentException.class,
                () -> service.saveResponse(escalationId, "   ", EscalationStatus.RESOLVED, "expert@company.com")
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> service.saveResponse(escalationId, "Valid answer", EscalationStatus.CANCELLED, "expert@company.com")
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> service.saveResponse(escalationId, "Valid answer", EscalationStatus.CLOSED, "expert@company.com")
        );
        assertNull(escalation.getResolutionText());
        assertNull(escalation.getResolutionId());
        assertNull(escalation.getResolutionUpdatedAt());

        escalation.transitionTo(EscalationStatus.CANCELLED, fixedInstant);
        assertThrows(
                IllegalArgumentException.class,
                () -> service.saveResponse(escalationId, "Valid answer", null, "expert@company.com")
        );
        verify(escalationRepository, never()).save(any());
    }

    @Test
    void getAnalyticsDeserializesJsonHandlesEmptyAndValidatesRange() {
        Instant from = Instant.parse("2026-11-18T00:00:00Z");
        Instant to = Instant.parse("2026-11-21T00:00:00Z");

        assertThrows(
                IllegalArgumentException.class,
                () -> service.getAnalytics(to, from, ChatChannel.SLACK)
        );

        String analyticsJson = """
                {
                  "total_escalations": 10,
                  "status_counts": [
                    {"status": "PENDING", "count": 4},
                    {"status": "RESOLVED", "count": 6}
                  ],
                  "resolved_count": 6,
                  "resolution_rate": 0.6,
                  "avg_resolution_time_ms": 5400000.0,
                  "p95_resolution_time_ms": 14400000.0,
                  "daily_trend": [
                    {"date": "2026-11-18", "total_escalations": 4, "resolved_count": 2},
                    {"date": "2026-11-19", "total_escalations": 6, "resolved_count": 4}
                  ]
                }
                """;
        when(escalationRepository.getAnalyticsJson(from, to, "SLACK")).thenReturn(analyticsJson);

        EscalationAnalyticsResponse analytics = service.getAnalytics(from, to, ChatChannel.SLACK);
        assertEquals(from, analytics.from());
        assertEquals(to, analytics.to());
        assertEquals(10L, analytics.totalEscalations());
        assertEquals(2, analytics.statusCounts().size());
        assertEquals(EscalationStatus.PENDING, analytics.statusCounts().get(0).status());
        assertEquals(6L, analytics.resolvedCount());
        assertEquals(0.6, analytics.resolutionRate());
        assertEquals(5400000.0, analytics.avgResolutionTimeMs());
        assertEquals(14400000.0, analytics.p95ResolutionTimeMs());
        assertEquals(2, analytics.dailyTrend().size());
        assertEquals(LocalDate.of(2026, 11, 18), analytics.dailyTrend().get(0).date());

        when(escalationRepository.getAnalyticsJson(from, to, null)).thenReturn(null);
        EscalationAnalyticsResponse empty = service.getAnalytics(from, to, null);
        assertEquals(0L, empty.totalEscalations());
        assertEquals(0L, empty.resolvedCount());
        assertNull(empty.resolutionRate());
        assertTrue(empty.statusCounts().isEmpty());
        assertTrue(empty.dailyTrend().isEmpty());
    }

    @Test
    void createOrGetPersistsFullQuestionContextAndExposesItInDetail() {
        GenerationDiagnostics diag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-ctx", ChatChannel.SLACK,
                QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.34, 1100, null, fixedInstant.minusSeconds(15)
        );
        String refsJson = """
                [{"title":"VPN Guide","url":"https://company.sharepoint.com/docs/vpn","document_id":"doc-vpn","chunk_id":"123e4567-e89b-12d3-a456-426614174000","score":0.39}]
                """.trim();
        EscalationDraft draft = new EscalationDraft(
                "req-ctx",
                "employee@company.com",
                "How do I request VPN access?",
                refsJson,
                fixedInstant.minusSeconds(15),
                fixedInstant.plusSeconds(885)
        );

        when(escalationRepository.findByQueryId("req-ctx")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-ctx")).thenReturn(Optional.of(diag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-ctx", fixedInstant)).thenReturn(Optional.of(draft));

        EscalationResponse created = service.createOrGet("req-ctx");

        ArgumentCaptor<Escalation> escalationCaptor = ArgumentCaptor.forClass(Escalation.class);
        verify(escalationRepository).saveAndFlush(escalationCaptor.capture());
        Escalation persisted = escalationCaptor.getValue();

        assertEquals(created.escalationId(), persisted.getId());
        assertEquals("req-ctx", persisted.getQueryId());
        assertEquals("employee@company.com", persisted.getRequesterEmail());
        assertEquals("How do I request VPN access?", persisted.getQuestionText());
        assertEquals(refsJson, persisted.getSourceReferences());

        EscalationStatusHistory initialHistory = new EscalationStatusHistory(
                UUID.randomUUID(), persisted.getId(), null, EscalationStatus.PENDING, null, fixedInstant
        );
        when(escalationRepository.findById(persisted.getId())).thenReturn(Optional.of(persisted));
        when(historyRepository.findByEscalationIdOrderByChangedAtAsc(persisted.getId())).thenReturn(List.of(initialHistory));

        EscalationDetail detail = service.getEscalationById(persisted.getId());
        assertEquals(created.escalationId(), detail.id());
        assertEquals("req-ctx", detail.queryId());
        assertEquals("employee@company.com", detail.requesterEmail());
        assertEquals("How do I request VPN access?", detail.questionText());
        assertEquals(1, detail.sourceReferences().size());
        assertEquals("doc-vpn", detail.sourceReferences().getFirst().documentId());
        assertEquals(ChatChannel.SLACK, detail.channel());
        assertEquals(QuestionOutcomeReasonCode.LOW_CONFIDENCE, detail.reasonCode());
        assertEquals(0.34, detail.confidenceScore());
        assertEquals(fixedInstant, detail.createdAt());
    }

    @Test
    void saveDraftAndExpiredWindowRespectConfiguredDraftTtl() {
        EscalationProperties properties = new EscalationProperties(Duration.ofMinutes(25));
        Clock clock = Clock.fixed(fixedInstant, ZoneId.of("UTC"));
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        EscalationService configuredService = new EscalationService(
                escalationRepository,
                draftRepository,
                historyRepository,
                diagnosticsRepository,
                diagnosticsService,
                operatorRepository,
                clock,
                objectMapper,
                TransactionOperations.withoutTransaction(),
                properties
        );

        configuredService.saveDraft("req-ttl", "user@company.com", "Question?", List.of());

        ArgumentCaptor<EscalationDraft> draftCaptor = ArgumentCaptor.forClass(EscalationDraft.class);
        verify(draftRepository).save(draftCaptor.capture());
        assertEquals(fixedInstant.plus(Duration.ofMinutes(25)), draftCaptor.getValue().getExpiresAt());

        GenerationDiagnostics diag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-ttl", ChatChannel.SLACK,
                QuestionOutcomeReasonCode.EMPTY_RETRIEVAL, 0.0, 500, null, fixedInstant.minusSeconds(2000)
        );
        when(escalationRepository.findByQueryId("req-ttl")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-ttl")).thenReturn(Optional.of(diag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-ttl", fixedInstant)).thenReturn(Optional.empty());

        EscalationDraftExpiredException ex = assertThrows(
                EscalationDraftExpiredException.class,
                () -> configuredService.createOrGet("req-ttl")
        );
        assertTrue(ex.getMessage().contains("25m"));
    }

    @Test
    void createOrGetPersistsMetadataJsonAndLeavesNullWhenOmitted() {
        GenerationDiagnostics diag = GenerationDiagnostics.safeNoAnswer(
                UUID.randomUUID(), "req-meta", ChatChannel.SLACK,
                QuestionOutcomeReasonCode.LOW_CONFIDENCE, 0.31, 1200, null, fixedInstant.minusSeconds(10)
        );
        EscalationDraft draft = new EscalationDraft(
                "req-meta",
                "oleh.pona@company.com",
                "Question?",
                "[]",
                fixedInstant.minusSeconds(10),
                fixedInstant.plusSeconds(890)
        );

        when(escalationRepository.findByQueryId("req-meta")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-meta")).thenReturn(Optional.of(diag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-meta", fixedInstant)).thenReturn(Optional.of(draft));

        service.createOrGet("req-meta", Map.of(
                "channel_id", "C012AB3CD",
                "message_ts", "1733076000.000100",
                "slack_user_id", "U012AB3CD"
        ));

        ArgumentCaptor<Escalation> captor = ArgumentCaptor.forClass(Escalation.class);
        verify(escalationRepository).saveAndFlush(captor.capture());
        String savedMetadata = captor.getValue().getMetadata();
        assertNotNull(savedMetadata);
        assertTrue(savedMetadata.contains("\"channel_id\":\"C012AB3CD\""));
        assertTrue(savedMetadata.contains("\"message_ts\":\"1733076000.000100\""));
        assertTrue(savedMetadata.contains("\"slack_user_id\":\"U012AB3CD\""));

        reset(escalationRepository, diagnosticsService, draftRepository);
        when(escalationRepository.findByQueryId("req-no-meta")).thenReturn(Optional.empty());
        when(diagnosticsService.findByQueryId("req-no-meta")).thenReturn(Optional.of(diag));
        when(draftRepository.findByQueryIdAndExpiresAtAfter("req-no-meta", fixedInstant)).thenReturn(Optional.of(draft));

        service.createOrGet("req-no-meta", null);
        ArgumentCaptor<Escalation> noMetaCaptor = ArgumentCaptor.forClass(Escalation.class);
        verify(escalationRepository).saveAndFlush(noMetaCaptor.capture());
        assertNull(noMetaCaptor.getValue().getMetadata());
    }

    @Test
    void getUserEscalationsPaginatesFiltersByStatusTrimsEmailAndValidatesInputs() {
        UUID id1 = UUID.randomUUID();
        Escalation esc1 = Escalation.createPending(
                id1,
                "req-user-1",
                "oleh.pona@company.com",
                "How to get internet compensation?",
                "[]",
                fixedInstant
        );
        esc1.recordResponse("See SharePoint.", UUID.randomUUID(), EscalationStatus.RESOLVED, fixedInstant.plusSeconds(60));

        when(escalationRepository.findByRequesterEmailOrderByCreatedAtDesc(
                eq("oleh.pona@company.com"),
                argThat(p -> p.getPageNumber() == 1 && p.getPageSize() == 10)
        )).thenReturn(new PageImpl<>(List.of(esc1), org.springframework.data.domain.PageRequest.of(1, 10), 11));

        PageResponse<UserEscalationItem> page = service.getUserEscalations("  oleh.pona@company.com  ", 1, 10, null);
        assertEquals(1, page.items().size());
        assertEquals(1, page.page());
        assertEquals(10, page.size());
        assertEquals(11L, page.totalElements());
        assertEquals(2, page.totalPages());

        UserEscalationItem item = page.items().getFirst();
        assertEquals(id1, item.id());
        assertEquals("req-user-1", item.queryId());
        assertEquals("How to get internet compensation?", item.questionText());
        assertEquals(EscalationStatus.RESOLVED, item.status());
        assertEquals("See SharePoint.", item.resolutionText());
        assertEquals(fixedInstant, item.createdAt());
        assertEquals(fixedInstant.plusSeconds(60), item.updatedAt());
        assertEquals(fixedInstant.plusSeconds(60), item.resolvedAt());

        when(escalationRepository.findByRequesterEmailAndStatusOrderByCreatedAtDesc(
                eq("oleh.pona@company.com"),
                eq(EscalationStatus.RESOLVED),
                argThat(p -> p.getPageNumber() == 0 && p.getPageSize() == 20)
        )).thenReturn(new PageImpl<>(List.of(esc1), org.springframework.data.domain.PageRequest.of(0, 20), 1));

        PageResponse<UserEscalationItem> filtered = service.getUserEscalations(
                "oleh.pona@company.com", 0, 20, EscalationStatus.RESOLVED
        );
        assertEquals(1, filtered.items().size());
        assertEquals(1L, filtered.totalElements());

        assertThrows(IllegalArgumentException.class, () -> service.getUserEscalations("  ", 0, 20, null));
        assertThrows(IllegalArgumentException.class, () -> service.getUserEscalations(null, 0, 20, null));
        assertThrows(IllegalArgumentException.class, () -> service.getUserEscalations("oleh.pona@company.com", -1, 20, null));
        assertThrows(IllegalArgumentException.class, () -> service.getUserEscalations("oleh.pona@company.com", 0, 0, null));
        assertThrows(IllegalArgumentException.class, () -> service.getUserEscalations("oleh.pona@company.com", 0, 101, null));
    }

    @Test
    void updateStatusPublishesStatusChangedEventOnlyWhenStatusTransitions() {
        UUID escalationId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-evt-status",
                "oleh.pona@company.com",
                "Question?",
                "[]",
                "{\"channel_id\":\"C012AB3CD\",\"message_ts\":\"1733076000.000100\"}",
                fixedInstant.minusSeconds(60)
        );
        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));

        service.updateStatus(escalationId, EscalationStatus.PENDING, "op@company.com");
        verify(eventPublisher, never()).publishEvent(any());

        service.updateStatus(escalationId, EscalationStatus.IN_PROGRESS, "op@company.com");
        ArgumentCaptor<EscalationStatusChangedEvent> eventCaptor =
                ArgumentCaptor.forClass(EscalationStatusChangedEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());

        EscalationStatusChangedEvent event = eventCaptor.getValue();
        assertEquals(escalationId, event.escalationId());
        assertEquals("req-evt-status", event.queryId());
        assertEquals(EscalationStatus.PENDING, event.previousStatus());
        assertEquals(EscalationStatus.IN_PROGRESS, event.status());
        assertNull(event.resolutionText());
        assertEquals("oleh.pona@company.com", event.requesterEmail());
        assertEquals(Map.of("channel_id", "C012AB3CD", "message_ts", "1733076000.000100"), event.metadata());
        assertEquals(fixedInstant, event.occurredAt());
    }

    @Test
    void saveResponsePublishesEventOnStatusTransitionAndInPlaceEdit() {
        UUID escalationId = UUID.randomUUID();
        UUID operatorId = UUID.randomUUID();
        Escalation escalation = Escalation.createPending(
                escalationId,
                "req-evt-resp",
                "oleh.pona@company.com",
                "Question?",
                "[]",
                "{\"channel_id\":\"C012AB3CD\",\"slack_user_id\":\"U012AB3CD\"}",
                fixedInstant.minusSeconds(60)
        );
        DashboardOperator operator = mock(DashboardOperator.class);
        when(operator.getId()).thenReturn(operatorId);
        when(operatorRepository.findByEmail("expert@company.com")).thenReturn(Optional.of(operator));
        when(escalationRepository.findById(escalationId)).thenReturn(Optional.of(escalation));
        when(historyRepository.findByEscalationIdOrderByChangedAtAsc(escalationId)).thenReturn(List.of());

        service.saveResponse(escalationId, "Initial answer", EscalationStatus.RESOLVED, "expert@company.com");
        service.saveResponse(escalationId, "Updated answer", EscalationStatus.RESOLVED, "expert@company.com");

        ArgumentCaptor<EscalationStatusChangedEvent> eventCaptor =
                ArgumentCaptor.forClass(EscalationStatusChangedEvent.class);
        verify(eventPublisher, times(2)).publishEvent(eventCaptor.capture());

        List<EscalationStatusChangedEvent> events = eventCaptor.getAllValues();
        assertEquals(EscalationStatus.PENDING, events.get(0).previousStatus());
        assertEquals(EscalationStatus.RESOLVED, events.get(0).status());
        assertEquals("Initial answer", events.get(0).resolutionText());

        assertEquals(EscalationStatus.RESOLVED, events.get(1).previousStatus());
        assertEquals(EscalationStatus.RESOLVED, events.get(1).status());
        assertEquals("Updated answer", events.get(1).resolutionText());
        assertEquals(Map.of("channel_id", "C012AB3CD", "slack_user_id", "U012AB3CD"), events.get(1).metadata());
    }
}
