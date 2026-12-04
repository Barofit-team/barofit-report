package com.barofit.report.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofit.report.repository.ReportRepository.ScoreItem;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

class AiTelemetryTest {
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void recordsOpenAiSuccessRateLimitAndTokens() throws Exception {
    AtomicInteger statusCode = new AtomicInteger(200);
    String successBody =
        """
        {
          "status": "completed",
          "usage": {
            "input_tokens": 120,
            "output_tokens": 40,
            "input_tokens_details": { "cached_tokens": 20 }
          },
          "output": [
            {
              "type": "message",
              "content": [
                {
                  "type": "output_text",
                  "text": "{\\"overallFeedback\\":\\"좋아요.\\",\\"exercises\\":[]}"
                }
              ]
            }
          ]
        }
        """;

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/responses",
        exchange -> {
          int code = statusCode.get();
          byte[] bytes = (code == 200 ? successBody : "{}").getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(code, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      var registry = new SimpleMeterRegistry();
      var telemetry = new AiTelemetry(registry, "gpt-6-luna", 1.0, 0.5, 2.0);
      var client =
          new OpenAiReportClient(
              json,
              "sk-test",
              "gpt-6-luna",
              "http://127.0.0.1:" + server.getAddress().getPort(),
              telemetry);

      var result = client.generate(Map.of("routineName", "상체"));
      assertThat(result.overallFeedback()).isEqualTo("좋아요.");
      assertThat(
              registry
                  .get("barofit.ai.request")
                  .tag("provider", "openai")
                  .tag("model", "gpt-6-luna")
                  .tag("outcome", "success")
                  .timer()
                  .count())
          .isEqualTo(1);
      assertThat(registry.get("barofit.ai.tokens").tag("kind", "input_uncached").counter().count())
          .isEqualTo(100.0);

      statusCode.set(429);
      assertThatThrownBy(() -> client.generate(Map.of("routineName", "상체")))
          .isInstanceOf(IOException.class);
      assertThat(
              registry
                  .get("barofit.ai.request")
                  .tag("provider", "openai")
                  .tag("outcome", "rate_limited")
                  .timer()
                  .count())
          .isEqualTo(1);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void recordsFallbackMetricWhenLlmFails() throws Exception {
    UUID user = UUID.randomUUID(), session = UUID.randomUUID(), set = UUID.randomUUID();
    UUID exId = UUID.randomUUID();
    var source =
        json.readTree(
            """
            {"status":"COMPLETED","endedAt":"2026-11-26T10:00:00Z","activeDurationSeconds":120,
             "sets":[{"routineSetId":"%s","actualReps":10,"errorCounts":{"HIP_DROP":2}}],
             "routineSnapshot":{"name":"상체 루틴","exercises":[
               {"id":"%s","exerciseId":"pushup","name":"푸시업","sets":[{"id":"%s"}]}
             ]}}
            """
                .formatted(set, exId, set));

    ReportSourceClient sources = mock(ReportSourceClient.class);
    ReportService reports = mock(ReportService.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    OpenAiReportClient llm = mock(OpenAiReportClient.class);
    AtomicReference<String> saved = new AtomicReference<>();

    when(sources.workout(anyString(), eq("Bearer test"))).thenReturn(source);
    when(reports.scoreItems(user, session))
        .thenReturn(List.of(new ScoreItem(set, "hip", "repetition", "repetitions", 8, 2)));
    when(jdbc.query(
            anyString(),
            org.mockito.ArgumentMatchers.<RowMapper<String>>any(),
            eq(user),
            eq(session)))
        .thenAnswer(inv -> saved.get() == null ? List.of() : List.of(saved.get()));
    when(jdbc.update(anyString(), eq(session), eq(user), anyString()))
        .thenAnswer(inv -> {
          saved.set(inv.getArgument(3));
          return 1;
        });
    when(llm.configured()).thenReturn(true);
    when(llm.generate(any())).thenThrow(new IOException("timeout"));

    var registry = new SimpleMeterRegistry();
    var telemetry = new AiTelemetry(registry, "", -1, -1, -1);
    var service = new GeneratedReportService(sources, reports, jdbc, json, llm, telemetry);

    var generated = service.generate(user, session, "Bearer test");
    assertThat(generated.generationMethod()).isEqualTo("TEMPLATE_V1");
    assertThat(registry.get("barofit.ai.fallback").tag("provider", "openai").counter().count())
        .isEqualTo(1.0);
  }
}
