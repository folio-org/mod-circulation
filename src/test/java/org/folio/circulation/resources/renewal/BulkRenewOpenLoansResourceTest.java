package org.folio.circulation.resources.renewal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

@ExtendWith(VertxExtension.class)
class BulkRenewOpenLoansResourceTest {
  private TestAppender appender;
  private org.apache.logging.log4j.core.Logger coreLogger;

  @BeforeEach
  void setUp() {
    appender = new TestAppender();
    appender.start();

    coreLogger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(
      BulkRenewOpenLoansResource.class);
    coreLogger.addAppender(appender);
    coreLogger.setLevel(Level.INFO);
  }

  @AfterEach
  void tearDown() {
    if (coreLogger != null && appender != null) {
      coreLogger.removeAppender(appender);
    }

    if (appender != null) {
      appender.stop();
    }
  }

  @Test
  void bulkRenewOpenLoansRouteIsRegistered() {
    Vertx vertx = Vertx.vertx();
    Router router = Router.router(vertx);
    HttpClient client = vertx.createHttpClient();

    new BulkRenewOpenLoansResource(client).register(router);

    assertTrue(router.getRoutes().stream()
      .anyMatch(route -> "/circulation/bulk-renew-open-loans".equals(route.getPath())));
  }

  @Test
  void bulkRenewOpenLoansLogsInboundRequestHeadersWithoutToken(Vertx vertx,
    VertxTestContext testContext) {

    Router router = Router.router(vertx);
    HttpClient client = vertx.createHttpClient();
    BulkRenewalJobGuard guard = new BulkRenewalJobGuard();

    new BulkRenewOpenLoansResource(client, new AcceptingService(guard)).register(router);

    vertx.createHttpServer()
      .requestHandler(router)
      .listen(0)
      .onComplete(testContext.succeeding(server ->
        WebClient.create(vertx)
          .post(server.actualPort(), "localhost", "/circulation/bulk-renew-open-loans")
          .putHeader("x-okapi-url", "https://okapi.example.org")
          .putHeader("x-okapi-token", "secret-token")
          .send()
          .onComplete(testContext.succeeding(response -> {
            assertEquals(204, response.statusCode());
            assertTrue(appender.hasMessageContaining("bulk renewal inbound request headers="));
            assertTrue(appender.hasMessageContaining("x-okapi-url=https://okapi.example.org"));
            assertFalse(appender.hasMessageContaining("secret-token"));

            server.close()
              .onComplete(testContext.succeeding(v -> testContext.completeNow()));
          }))));
  }

  @Test
  void bulkRenewOpenLoansReturnsNoContentToPostRequests(Vertx vertx,
    VertxTestContext testContext) {

    Router router = Router.router(vertx);
    HttpClient client = vertx.createHttpClient();

    new BulkRenewOpenLoansResource(client,
      new AcceptingService(new BulkRenewalJobGuard())).register(router);

    vertx.createHttpServer()
      .requestHandler(router)
      .listen(0)
      .onComplete(testContext.succeeding(server ->
        WebClient.create(vertx)
          .post(server.actualPort(), "localhost", "/circulation/bulk-renew-open-loans")
          .send()
          .onComplete(testContext.succeeding(response -> {
            assertEquals(204, response.statusCode());

            server.close()
              .onComplete(testContext.succeeding(v -> testContext.completeNow()));
          }))));
  }

  @Test
  void bulkRenewOpenLoansReturnsBadRequestWhenJobIsNotAccepted(Vertx vertx,
    VertxTestContext testContext) {

    Router router = Router.router(vertx);
    HttpClient client = vertx.createHttpClient();
    BulkRenewalJobGuard guard = new BulkRenewalJobGuard();

    new BulkRenewOpenLoansResource(client, new RejectingService(guard)).register(router);

    vertx.createHttpServer()
      .requestHandler(router)
      .listen(0)
      .onComplete(testContext.succeeding(server ->
        WebClient.create(vertx)
          .post(server.actualPort(), "localhost", "/circulation/bulk-renew-open-loans")
          .send()
          .onComplete(testContext.succeeding(response -> {
            assertEquals(400, response.statusCode());
            assertEquals("bulk renewal job active or outside renewal time window", response.bodyAsString());

            server.close()
              .onComplete(testContext.succeeding(v -> testContext.completeNow()));
          }))));
  }

  @Test
  void bulkRenewalWebContextDetachesHeadersFromSourceMap() {
    Map<String, String> headers = new HashMap<>();
    headers.put("x-okapi-user-id", "user-1");

    BulkRenewalWebContext context = new BulkRenewalWebContext(headers);
    headers.put("x-okapi-user-id", "user-2");

    assertEquals("user-1", context.getUserId());
    var unmodifiableHeaders = context.getHeaders();
    assertThrows(UnsupportedOperationException.class,
      () -> unmodifiableHeaders.put("another-header", "value"));
  }

  @Test
  void bulkRenewalWebContextFindsCanonicalOkapiUserHeader() {
    Map<String, String> headers = Map.of("X-Okapi-User-Id", "user-1");

    BulkRenewalWebContext context = new BulkRenewalWebContext(headers);

    assertEquals("user-1", context.getUserId());
  }

  @Test
  void bulkRenewOpenLoansResourceCreatesDefaultServicePerInstance() throws Exception {
    Vertx vertx = Vertx.vertx();
    HttpClient client = vertx.createHttpClient();

    BulkRenewOpenLoansResource first = new BulkRenewOpenLoansResource(client);
    BulkRenewOpenLoansResource second = new BulkRenewOpenLoansResource(client);
    Field serviceField = BulkRenewOpenLoansResource.class.getDeclaredField("service");
    serviceField.setAccessible(true);

    assertNotSame(serviceField.get(first), serviceField.get(second));
  }

  private static final class RejectingService extends BulkRenewOpenLoansService {
    private RejectingService(BulkRenewalJobGuard guard) {
      super(guard, (jobId, detachedContext) -> BulkRenewOpenLoansService.noOpRunner());
    }

    @Override
    public boolean trigger(BulkRenewalWebContext detachedContext) {
      return false;
    }
  }

  private static final class AcceptingService extends BulkRenewOpenLoansService {
    private AcceptingService(BulkRenewalJobGuard guard) {
      super(guard,  (jobId, detachedContext) -> BulkRenewOpenLoansService.noOpRunner());
    }

    @Override
    public boolean trigger(BulkRenewalWebContext detachedContext) {
      return true;
    }
  }

  private static final class TestAppender extends AbstractAppender {
    private final List<LogEvent> events = new ArrayList<>();

    private TestAppender() {
      super("BulkRenewOpenLoansResourceTestAppender", null,
        PatternLayout.createDefaultLayout(), false, Property.EMPTY_ARRAY);
    }

    @Override
    public void append(LogEvent event) {
      events.add(event.toImmutable());
    }

    private boolean hasMessageContaining(String fragment) {
      return events.stream()
        .map(event -> event.getMessage().getFormattedMessage())
        .anyMatch(message -> message.contains(fragment));
    }
  }
}
