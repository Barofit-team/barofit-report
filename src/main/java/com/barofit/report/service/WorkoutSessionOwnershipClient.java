package com.barofit.report.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Workout 서비스가 소유한 세션을 호출자의 JWT로 확인한다. */
@Component
public class WorkoutSessionOwnershipClient {
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(WorkoutSessionOwnershipClient.class);
  private final tools.jackson.databind.ObjectMapper mapper =
      new tools.jackson.databind.ObjectMapper();
  private final HttpClient http;
  private final URI baseUri;

  @Autowired
  public WorkoutSessionOwnershipClient(
      @Value("${barofit.workout.base-url:http://localhost:3006}") String baseUrl) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(), URI.create(baseUrl));
  }

  WorkoutSessionOwnershipClient(HttpClient http, URI baseUri) {
    this.http = http;
    this.baseUri = baseUri;
  }

  public void requireOwned(UUID sessionId, String authorization) {
    fetchOwned(sessionId, authorization);
  }

  public tools.jackson.databind.JsonNode ownedSession(UUID sessionId, String authorization) {
    String body = fetchOwned(sessionId, authorization);
    try {
      var session = mapper.readTree(body);
      if (session == null
          || !session.isObject()
          || !sessionId.toString().equals(session.path("id").asText()))
        throw new IllegalArgumentException("Invalid workout session response");
      return session;
    } catch (RuntimeException ex) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Invalid workout session response", ex);
    }
  }

  private String fetchOwned(UUID sessionId, String authorization) {
    if (authorization == null
        || !authorization.startsWith("Bearer ")
        || authorization.substring(7).isBlank()) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
    }
    URI uri = baseUri.resolve("/api/v1/workout-sessions/" + sessionId);
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .header("Authorization", authorization)
            .timeout(Duration.ofSeconds(3))
            .GET()
            .build();
    long started = System.nanoTime();
    try {
      var response = http.send(request, HttpResponse.BodyHandlers.ofString());
      int status = response.statusCode();
      if (status == 200) return response.body();
      log.warn(
          "Workout ownership lookup returned status={} elapsedMs={}",
          status,
          (System.nanoTime() - started) / 1_000_000);
      if (status == 401 || status == 403) {
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Workout authentication failed");
      }
      if (status == 404) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workout session not found");
      }
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Workout ownership lookup failed");
    } catch (ResponseStatusException ex) {
      throw ex;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Workout ownership lookup interrupted", ex);
    } catch (Exception ex) {
      log.warn(
          "Workout ownership lookup failed exception={} elapsedMs={}",
          ex.getClass().getSimpleName(),
          (System.nanoTime() - started) / 1_000_000);
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Workout ownership lookup failed", ex);
    }
  }
}
