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
      assertEquals(5, calls.get());
      assertEquals(
          HttpStatus.UNAUTHORIZED,
          assertThrows(
                  ResponseStatusException.class,
                  () -> client.ownedPlannedSets(owner, session, null))
              .getStatusCode());
      assertEquals(5, calls.get());
      millis.set(30_001);
      client.ownedPlannedSets(owner, session, "Bearer owner");
      assertEquals(6, calls.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void retriesOnlySafeGetOnceInsideTheOriginalThreeSecondBudget() throws Exception {
    var http = org.mockito.Mockito.mock(HttpClient.class);
    var response = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
    UUID id = UUID.randomUUID();
    var nanos = new java.util.concurrent.atomic.AtomicLong();
    org.mockito.Mockito.when(response.statusCode()).thenReturn(200);
    org.mockito.Mockito.when(response.body()).thenReturn("{\"id\":\"" + id + "\"}");
    org.mockito.Mockito.when(
            http.send(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class)))
        .thenAnswer(invocation -> {
          nanos.set(2_500_000_000L);
          throw new java.net.http.HttpTimeoutException("transient");
        })
        .thenReturn(response);
    var client =
        new WorkoutSessionOwnershipClient(
            http, URI.create("http://local"), java.time.Clock.systemUTC(), nanos::get);
    assertEquals(id.toString(), client.ownedSession(id, "Bearer owner").path("id").asText());
    var requests = org.mockito.ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
    org.mockito.Mockito.verify(http, org.mockito.Mockito.times(2))
        .send(
            requests.capture(),
            org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class));
    assertEquals(
        java.time.Duration.ofMillis(2500), requests.getAllValues().get(0).timeout().orElseThrow());
    assertEquals(
        java.time.Duration.ofMillis(500), requests.getAllValues().get(1).timeout().orElseThrow());
    assertTrue(requests.getAllValues().stream().allMatch(r -> r.method().equals("GET")));
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void permanentStatusIsNotRetriedAndRepeatedIoErrorsAreBounded() throws Exception {
    var http = org.mockito.Mockito.mock(HttpClient.class);
    var response = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
    org.mockito.Mockito.when(response.statusCode()).thenReturn(404);
    org.mockito.Mockito.when(
            http.send(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class)))
        .thenReturn(response);
    var client = new WorkoutSessionOwnershipClient(http, URI.create("http://local"));
    assertEquals(
        HttpStatus.NOT_FOUND,
        assertThrows(
                ResponseStatusException.class,
                () -> client.requireOwned(UUID.randomUUID(), "Bearer owner"))
            .getStatusCode());
    org.mockito.Mockito.verify(http, org.mockito.Mockito.times(1))
        .send(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class));
    org.mockito.Mockito.reset(http);
    org.mockito.Mockito.when(
            http.send(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class)))
        .thenThrow(new java.io.IOException("network"));
    assertEquals(
        HttpStatus.SERVICE_UNAVAILABLE,
        assertThrows(
                ResponseStatusException.class,
                () -> client.requireOwned(UUID.randomUUID(), "Bearer owner"))
            .getStatusCode());
    org.mockito.Mockito.verify(http, org.mockito.Mockito.times(2))
        .send(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class));
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void planContextUsesLightweightRouteAndRollingFallbackSharesTotalBudget() throws Exception {
    var http = org.mockito.Mockito.mock(HttpClient.class);
    var missing = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
    var found = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
    UUID owner = UUID.randomUUID(), id = UUID.randomUUID();
    var nanos = new java.util.concurrent.atomic.AtomicLong();
    org.mockito.Mockito.when(missing.statusCode()).thenReturn(404);
    org.mockito.Mockito.when(found.statusCode()).thenReturn(200);
    org.mockito.Mockito.when(found.body())
        .thenReturn("{\"id\":\"" + id + "\",\"routineSnapshot\":{\"exercises\":[]}}");
    org.mockito.Mockito.when(
            http.send(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class)))
        .thenAnswer(call -> {
          nanos.addAndGet(java.time.Duration.ofSeconds(2).toNanos());
          return missing;
        })
        .thenReturn(found);
    var client =
        new WorkoutSessionOwnershipClient(
            http, URI.create("http://local"), java.time.Clock.systemUTC(), nanos::get);
    assertTrue(client.ownedPlannedSets(owner, id, "Bearer owner").isEmpty());
    client.ownedPlannedSets(owner, id, "Bearer owner");
    var requests = org.mockito.ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
    org.mockito.Mockito.verify(http, org.mockito.Mockito.times(2))
        .send(
            requests.capture(),
            org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class));
    assertEquals(
        "/api/v1/workout-sessions/" + id + "/plan-context",
        requests.getAllValues().get(0).uri().getPath());
    assertEquals("/api/v1/workout-sessions/" + id, requests.getAllValues().get(1).uri().getPath());
    assertEquals(
        java.time.Duration.ofSeconds(1), requests.getAllValues().get(1).timeout().orElseThrow());
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void planContextNeverFallsBackOnAuthenticationOrServiceErrors() throws Exception {
    for (int status : new int[] {401, 403, 503}) {
      var http = org.mockito.Mockito.mock(HttpClient.class);
      var response = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
      org.mockito.Mockito.when(response.statusCode()).thenReturn(status);
      org.mockito.Mockito.when(
              http.send(
                  org.mockito.ArgumentMatchers.any(),
                  org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class)))
          .thenReturn(response);
      var client = new WorkoutSessionOwnershipClient(http, URI.create("http://local"));
      var error =
          assertThrows(
              ResponseStatusException.class,
              () -> client.ownedPlannedSets(UUID.randomUUID(), UUID.randomUUID(), "Bearer owner"));
      assertEquals(
          status == 503 ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.UNAUTHORIZED,
          error.getStatusCode());
      org.mockito.Mockito.verify(http, org.mockito.Mockito.times(1))
          .send(
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any(java.net.http.HttpResponse.BodyHandler.class));
    }
  }
}
