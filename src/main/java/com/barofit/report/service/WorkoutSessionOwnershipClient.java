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

  private record Key(UUID userId, UUID sessionId) {}

  private record Context(java.util.Map<UUID, String> exercises, long expiresAt) {}

  private final java.util.LinkedHashMap<Key, Context> contexts =
      new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<Key, Context> eldest) {
          return size() > 2048;
        }
      };
  private final java.time.Clock clock;
  private final HttpClient http;
  private final URI baseUri;

  @Autowired
  public WorkoutSessionOwnershipClient(
      @Value("${barofit.workout.base-url:http://localhost:3006}") String baseUrl) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(), URI.create(baseUrl));
  }

  WorkoutSessionOwnershipClient(HttpClient http, URI baseUri) {
    this(http, baseUri, java.time.Clock.systemUTC());
  }

  WorkoutSessionOwnershipClient(HttpClient http, URI baseUri, java.time.Clock clock) {
    this.http = http;
    this.baseUri = baseUri;
    this.clock = clock;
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

  /**
   * Short-lived, user-scoped cache of immutable owner/snapshot validation only. The controller
   * supplies the authenticated principal, never a client-provided user ID. Workout forbids
   * owner/snapshot changes. Mutable status and results are never cached.
   */
  public java.util.Map<UUID, String> ownedPlannedSets(
      UUID userId, UUID sessionId, String authorization) {
    if (userId == null
        || authorization == null
        || !authorization.startsWith("Bearer ")
        || authorization.substring(7).isBlank())
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
    Key key = new Key(userId, sessionId);
    long now = clock.millis();
    synchronized (contexts) {
      Context found = contexts.get(key);
      if (found != null && now < found.expiresAt()) return found.exercises();
      contexts.remove(key);
    }
    var session = ownedSession(sessionId, authorization);
    var planned = new java.util.HashMap<UUID, String>();
    try {
      for (var exercise : session.path("routineSnapshot").path("exercises"))
        for (var set : exercise.path("sets"))
          planned.put(
              UUID.fromString(set.path("id").asText()), exercise.path("exerciseId").asText());
    } catch (IllegalArgumentException ex) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Invalid workout plan response", ex);
    }
    var immutable = java.util.Map.copyOf(planned);
    synchronized (contexts) {
      contexts.put(key, new Context(immutable, clock.millis() + 30_000));
    }
    return immutable;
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
