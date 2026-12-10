package com.barofit.report.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.barofit.report.service.ReportService;
import com.barofit.report.service.WorkoutSessionOwnershipClient;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class ReportControllerHttpTest {

  private final ReportService service = mock(ReportService.class);
  private final WorkoutSessionOwnershipClient ownership = mock(WorkoutSessionOwnershipClient.class);

  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new ReportController(service, ownership, new ObjectMapper()))
          .setMessageConverters(
              new StringHttpMessageConverter(), new JacksonJsonHttpMessageConverter())
          .build();

  @Test
  void rejectsUnauthenticatedSessionSummary() throws Exception {

    UUID sessionId = UUID.randomUUID();

    mvc.perform(get("/api/v1/reports/sessions/" + sessionId + "/summary"))
        .andExpect(status().isUnauthorized());

    verifyNoInteractions(service);
  }

  @Test
  void authenticatedUserCanReadOwnSummary() throws Exception {

    UUID userId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();

    when(service.getSessionSummary(userId, sessionId))
        .thenReturn(
            Map.of(
                "sessionId",
                sessionId.toString(),
                "setCount",
                2,
                "totalReps",
                20,
                "postureItems",
                List.of()));

    Principal principal = () -> userId.toString();

    mvc.perform(get("/api/v1/reports/sessions/" + sessionId + "/summary").principal(principal))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.setCount").value(2))
        .andExpect(jsonPath("$.totalReps").value(20));

    verify(service).getSessionSummary(userId, sessionId);
  }

  @Test
  void authenticatedUserCanReadSessionSets() throws Exception {

    UUID userId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();

    when(service.getSessionSets(userId, sessionId)).thenReturn(List.of());

    Principal principal = () -> userId.toString();

    mvc.perform(get("/api/v1/reports/sessions/" + sessionId + "/sets").principal(principal))
        .andExpect(status().isOk())
        .andExpect(content().json("[]"));

    verify(service).getSessionSets(userId, sessionId);
  }

  @Test
  void authenticatedUserCanSaveSet() throws Exception {

    UUID userId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();

    Principal principal = () -> userId.toString();

    String payload =
        """
        {
          "schemaVersion": "2.0",
          "type": "set.completed",
          "exercise": "pushup",
          "engineVersion": "http-test",
          "summary": {
            "schemaVersion": "2.0",
            "exercise": "pushup",
            "engineVersion": "http-test",
            "count": 10,
            "items": {}
          }
        }
        """;

    when(service.saveSet(
            eq(userId),
            eq(sessionId),
            eq(setId),
            any(tools.jackson.databind.JsonNode.class),
            isNull()))
        .thenReturn(
            Map.of(
                "setId", setId,
                "sessionId", sessionId,
                "status", "saved"));

    mvc.perform(
            post("/api/v1/reports/sessions/" + sessionId + "/sets/" + setId)
                .principal(principal)
                .header("Authorization", "Bearer owner-token")
                .contentType("application/json")
                .content(payload))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("saved"));

    verify(service)
        .saveSet(
            eq(userId),
            eq(sessionId),
            eq(setId),
            any(tools.jackson.databind.JsonNode.class),
            isNull());
    verify(ownership).requireOwned(sessionId, "Bearer owner-token");
  }

  @Test
  void refusesSetWhenWorkoutDoesNotConfirmOwnership() throws Exception {
    UUID userId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();
    doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "Workout session not found"))
        .when(ownership)
        .requireOwned(sessionId, "Bearer owner-token");

    mvc.perform(
            post("/api/v1/reports/sessions/" + sessionId + "/sets/" + setId)
                .principal(() -> userId.toString())
                .header("Authorization", "Bearer owner-token")
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isNotFound());

    verifyNoInteractions(service);
  }

  @Test
  void rejectsUnauthenticatedSetSubmission() throws Exception {

    UUID sessionId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();

    mvc.perform(
            post("/api/v1/reports/sessions/" + sessionId + "/sets/" + setId)
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isUnauthorized());

    verifyNoInteractions(service);
  }

  @Test
  void rejectsInvalidSetPayload() throws Exception {

    UUID userId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();

    Principal principal = () -> userId.toString();

    when(service.saveSet(
            eq(userId),
            eq(sessionId),
            eq(setId),
            any(tools.jackson.databind.JsonNode.class),
            isNull()))
        .thenThrow(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported Pose contract"));

    mvc.perform(
            post("/api/v1/reports/sessions/" + sessionId + "/sets/" + setId)
                .principal(principal)
                .contentType("application/json")
                .content(
                    """
                    {
                      "schemaVersion": "1.0",
                      "type": "set.completed",
                      "exercise": "pushup",
                      "engineVersion": "http-test",
                      "summary": {}
                    }
                    """))
        .andExpect(status().isBadRequest());
  }

  @Test
  void rejectsConflictingSetSubmission() throws Exception {

    UUID userId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();

    Principal principal = () -> userId.toString();

    when(service.saveSet(
            eq(userId),
            eq(sessionId),
            eq(setId),
            any(tools.jackson.databind.JsonNode.class),
            isNull()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.CONFLICT, "Set ID reused with different payload"));

    mvc.perform(
            post("/api/v1/reports/sessions/" + sessionId + "/sets/" + setId)
                .principal(principal)
                .contentType("application/json")
                .content(
                    """
                    {
                      "schemaVersion": "2.0",
                      "type": "set.completed",
                      "exercise": "pushup",
                      "engineVersion": "http-test",
                      "summary": {
                        "schemaVersion": "2.0",
                        "exercise": "pushup",
                        "engineVersion": "http-test",
                        "count": 10,
                        "items": {}
                      }
                    }
                    """))
        .andExpect(status().isConflict());
  }

  @Test
  void boundSetUsesOneOwnedSnapshotAndStillValidatesPlannedExercise() throws Exception {
    UUID user = UUID.randomUUID(),
        session = UUID.randomUUID(),
        set = UUID.randomUUID(),
        planned = UUID.randomUUID();
    var snapshot =
        new ObjectMapper()
            .readTree(
                "{\"id\":\""
                    + session
                    + "\",\"routineSnapshot\":{\"exercises\":[{\"exerciseId\":\"push-up\",\"sets\":[{\"id\":\""
                    + planned
                    + "\"}]}]}}");
    when(ownership.ownedPlannedSets(user, session, "Bearer owner-token"))
        .thenReturn(Map.of(planned, "push-up"));
    mvc.perform(
            post("/api/v1/reports/sessions/" + session + "/sets/" + set)
                .principal(() -> user.toString())
                .header("Authorization", "Bearer owner-token")
                .header("X-Routine-Set-Id", planned.toString())
                .contentType("application/json")
                .content("{\"exercise\":\"pushup\"}"))
        .andExpect(status().isCreated());
    verify(ownership, times(1)).ownedPlannedSets(user, session, "Bearer owner-token");
    verifyNoMoreInteractions(ownership);
    verify(service).saveSet(eq(user), eq(session), eq(set), any(), isNull(), eq(planned));
    mvc.perform(
            post("/api/v1/reports/sessions/" + session + "/sets/" + UUID.randomUUID())
                .principal(() -> user.toString())
                .header("Authorization", "Bearer owner-token")
                .header("X-Routine-Set-Id", planned.toString())
                .contentType("application/json")
                .content("{\"exercise\":\"squat\"}"))
        .andExpect(status().isBadRequest());
    verifyNoMoreInteractions(service);
  }

  @Test
  void boundSetDoesNotWriteWhenOwnedSnapshotIsUnavailableOrUnowned() throws Exception {
    UUID user = UUID.randomUUID(), session = UUID.randomUUID(), planned = UUID.randomUUID();
    for (HttpStatus error :
        List.of(HttpStatus.NOT_FOUND, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.UNAUTHORIZED)) {
      doThrow(new ResponseStatusException(error))
          .when(ownership)
          .ownedPlannedSets(user, session, "Bearer owner-token");
      mvc.perform(
              post("/api/v1/reports/sessions/" + session + "/sets/" + UUID.randomUUID())
                  .principal(() -> user.toString())
                  .header("Authorization", "Bearer owner-token")
                  .header("X-Routine-Set-Id", planned.toString())
                  .contentType("application/json")
                  .content("{\"exercise\":\"pushup\"}"))
          .andExpect(status().is(error.value()));
    }
    verifyNoInteractions(service);
  }
}
