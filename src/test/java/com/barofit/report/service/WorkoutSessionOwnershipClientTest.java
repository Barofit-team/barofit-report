package com.barofit.report.service;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class WorkoutSessionOwnershipClientTest {
  @Test
  void forwardsTokenAndRequiresAnOwnedSession() throws Exception {
    UUID sessionId = UUID.randomUUID();
    AtomicReference<String> path = new AtomicReference<>();
    AtomicReference<String> bearer = new AtomicReference<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/workout-sessions",
        exchange -> {
          path.set(exchange.getRequestURI().getPath());
          bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    try {
      var client =
          new WorkoutSessionOwnershipClient(
              HttpClient.newHttpClient(),
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
      client.requireOwned(sessionId, "Bearer user-token");
      assertEquals("/api/v1/workout-sessions/" + sessionId, path.get());
      assertEquals("Bearer user-token", bearer.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rejectsMissingOrUnownedSession() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/workout-sessions",
        exchange -> {
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    try {
      var client =
          new WorkoutSessionOwnershipClient(
              HttpClient.newHttpClient(),
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
      var missing =
          assertThrows(
              ResponseStatusException.class,
              () -> client.requireOwned(UUID.randomUUID(), "Bearer user-token"));
      assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
      var unauthenticated =
          assertThrows(
              ResponseStatusException.class, () -> client.requireOwned(UUID.randomUUID(), null));
      assertEquals(HttpStatus.UNAUTHORIZED, unauthenticated.getStatusCode());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void returnsSnapshotWithOneAuthenticatedRequestAndRejectsWrongSession() throws Exception {
    UUID id = UUID.randomUUID();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/workout-sessions",
        exchange -> {
          calls.incrementAndGet();
          byte[] body =
              ("{\"id\":\"" + id + "\",\"routineSnapshot\":{\"exercises\":[]}}")
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      var client =
          new WorkoutSessionOwnershipClient(
              HttpClient.newHttpClient(),
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
      assertEquals(id.toString(), client.ownedSession(id, "Bearer test").path("id").asText());
      assertEquals(1, calls.get());
      var error =
          assertThrows(
              ResponseStatusException.class,
              () -> client.ownedSession(UUID.randomUUID(), "Bearer test"));
      assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void plannedContextCacheIsUserScopedExpiresAndNeverCachesFailures() throws Exception {
    UUID session = UUID.randomUUID(), set = UUID.randomUUID(), owner = UUID.randomUUID();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var millis = new java.util.concurrent.atomic.AtomicLong(0);
    var clock =
        new java.time.Clock() {
          public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
          }

          public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          public java.time.Instant instant() {
            return java.time.Instant.ofEpochMilli(millis.get());
          }
        };
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/workout-sessions",
        exchange -> {
          calls.incrementAndGet();
          if (!"Bearer owner".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
          }
          byte[] body =
              ("{\"id\":\""
                      + session
                      + "\",\"routineSnapshot\":{\"exercises\":[{\"exerciseId\":\"push-up\",\"sets\":[{\"id\":\""
                      + set
                      + "\"}]}]}}")
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      var client =
          new WorkoutSessionOwnershipClient(
              HttpClient.newHttpClient(),
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
              clock);
      var plan = client.ownedPlannedSets(owner, session, "Bearer owner");
      assertEquals("push-up", plan.get(set));
      assertThrows(UnsupportedOperationException.class, () -> plan.put(UUID.randomUUID(), "squat"));
      client.ownedPlannedSets(owner, session, "Bearer owner");
      assertEquals(1, calls.get());
      UUID stranger = UUID.randomUUID();
      for (int i = 0; i < 2; i++)
        assertEquals(
            HttpStatus.NOT_FOUND,
            assertThrows(
                    ResponseStatusException.class,
                    () -> client.ownedPlannedSets(stranger, session, "Bearer stranger"))
                .getStatusCode());
      assertEquals(3, calls.get());
      assertEquals(
          HttpStatus.UNAUTHORIZED,
          assertThrows(
                  ResponseStatusException.class,
                  () -> client.ownedPlannedSets(owner, session, null))
              .getStatusCode());
      assertEquals(3, calls.get());
      millis.set(30_001);
      client.ownedPlannedSets(owner, session, "Bearer owner");
      assertEquals(4, calls.get());
    } finally {
      server.stop(0);
    }
  }
}
