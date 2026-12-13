package com.barofit.report.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.barofit.report.repository.ReportRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class ReportServiceTest {

  private ReportRepository repository;
  private ReportService service;
  private ObjectMapper mapper;

  @BeforeEach
  void setUp() {
    repository = mock(ReportRepository.class);
    mapper = new ObjectMapper();
    var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
    when(manager.getTransaction(any()))
        .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
    service = new ReportService(repository, mapper, manager);
  }

  @Test
  void rejectsUnsupportedSchemaVersion() throws Exception {
    var payload =
        mapper.readTree(
            """
            {
              "schemaVersion": "1.0",
              "type": "set.completed",
              "exercise": "pushup",
              "engineVersion": "test",
              "summary": {}
            }
            """);

    assertThrows(
        ResponseStatusException.class,
        () -> service.saveSet(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), payload));

    verifyNoInteractions(repository);
  }

  @Test
  void rejectsMissingSummary() throws Exception {
    var payload =
        mapper.readTree(
            """
            {
              "schemaVersion": "2.0",
              "type": "set.completed",
              "exercise": "pushup",
              "engineVersion": "test"
            }
            """);

    assertThrows(
        ResponseStatusException.class,
        () -> service.saveSet(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), payload));

    verifyNoInteractions(repository);
  }

  @Test
  void acceptsNewExerciseAndPreservesOfflinePerformedTime() throws Exception {
    UUID user = UUID.randomUUID(), session = UUID.randomUUID(), set = UUID.randomUUID();
    when(repository.findSet(set)).thenReturn(null);
    var payload =
        mapper.readTree(
            """
            {"schemaVersion":"2.0","type":"set.completed","exercise":"squat","engineVersion":"test",
             "summary":{"schemaVersion":"2.0","exercise":"squat","engineVersion":"test",
                        "count":10,"items":{}}}
            """);
    service.saveSet(user, session, set, payload, "2026-10-25T15:10:00Z");
    verify(repository)
        .insertSet(
            eq(user),
            eq(session),
            eq(set),
            eq("squat"),
            eq("test"),
            isNull(),
            eq(10),
            isNull(),
            isNull(),
            isNull(),
            eq(Instant.parse("2026-10-25T15:10:00Z")),
            anyString(),
            isNull());
  }

  @Test
  void dailyUsesSeoulMidnightForOfflineRecords() {
    UUID user = UUID.randomUUID();
    service.getDailySummary(user, LocalDate.of(2026, 10, 26));
    verify(repository)
        .findPeriodSummary(
            user, Instant.parse("2026-10-25T15:00:00Z"), Instant.parse("2026-10-26T15:00:00Z"));
  }

  @Test
  void invalidPostureItemDoesNotAcquireDatabaseConnection() {
    var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
    var isolated = new ReportService(repository, mapper, manager);
    var payload =
        mapper.readTree(
            """
            {"schemaVersion":"2.0","type":"set.completed","exercise":"squat","engineVersion":"test",
             "summary":{"schemaVersion":"2.0","exercise":"squat","engineVersion":"test","count":10,
             "items":{"bad":{"aggregationBasis":"repetition","unit":"repetitions","compliant":9,
             "warning":1,"unknown":0,"notApplicable":0,"evaluated":99,"compliancePct":90}}}}
            """);
    assertThrows(
        ResponseStatusException.class,
        () -> isolated.saveSet(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), payload));
    verifyNoInteractions(repository, manager);
  }
}
