package org.folio.circulation.resources.renewal;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.folio.circulation.support.utils.ClockUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;

class AutomaticBulkRenewalApiTest {
  private Vertx vertx;
  private WebClient client;
  private HttpServer module;
  private HttpServer storage;
  private AtomicReference<JsonObject> setting;
  private AtomicReference<JsonObject> job;
  private AtomicInteger loansFetched;
  private AtomicInteger settingCreates;
  private volatile int settingsStatus;

  @BeforeEach
  void setup() throws Exception {
    vertx = Vertx.vertx();
    client = WebClient.create(vertx);
    setting = new AtomicReference<>();
    job = new AtomicReference<>();
    loansFetched = new AtomicInteger();
    settingCreates = new AtomicInteger();
    settingsStatus = 200;
    ClockUtil.setClock(Clock.fixed(Instant.parse("2026-11-25T02:00:00Z"), ZoneOffset.UTC));
    Router api = Router.router(vertx);
    api.route().handler(BodyHandler.create());
    api.get("/locale").handler(ctx -> ctx.json(new JsonObject().put("timezone", "UTC")));
    api.get("/circulation-settings-storage/circulation-settings").handler(ctx -> {
      ctx.response().setStatusCode(settingsStatus);
      ctx.json(new JsonObject().put("circulationSettings", new JsonArray(
        setting.get() == null ? List.of() : List.of(setting.get())))
        .put("totalRecords", setting.get() == null ? 0 : 1));
    });
    api.post("/circulation-settings-storage/circulation-settings").handler(ctx -> {
      setting.set(ctx.body().asJsonObject());
      settingCreates.incrementAndGet();
      ctx.response().setStatusCode(201);
      ctx.json(setting.get());
    });
    api.get("/bulk-renewal-job-storage/bulk-renewal-jobs").handler(ctx -> {
      JsonObject current = job.get();
      boolean activeOnly = ctx.request().getParam("query").contains("status");
      boolean include = current != null && (!activeOnly
        || List.of("RUNNING", "STOPPING").contains(current.getString("status")));
      ctx.json(new JsonObject().put("bulkRenewalJobs", new JsonArray(
        include ? List.of(current) : List.of())).put("totalRecords", include ? 1 : 0));
    });
    api.post("/bulk-renewal-job-storage/bulk-renewal-jobs").handler(ctx -> {
      JsonObject created = ctx.body().asJsonObject().put("_version", 1);
      job.set(created);
      ctx.response().setStatusCode(201);
      ctx.json(created);
    });
    api.get("/bulk-renewal-job-storage/bulk-renewal-jobs/:id").handler(ctx -> {
      if (job.get() == null || !job.get().getString("id").equals(ctx.pathParam("id"))) {
        ctx.response().setStatusCode(404).end();
      } else {
        ctx.json(job.get());
      }
    });
    api.put("/bulk-renewal-job-storage/bulk-renewal-jobs/:id").handler(ctx -> {
      JsonObject updated = ctx.body().asJsonObject();
      assertEquals(job.get().getInteger("_version"), updated.getInteger("_version"));
      job.set(updated.put("_version", updated.getInteger("_version") + 1));
      ctx.response().setStatusCode(204).end();
    });
    api.get("/loan-storage/loans").handler(ctx -> {
      loansFetched.incrementAndGet();
      ctx.json(new JsonObject().put("loans", new JsonArray()).put("totalRecords", 0));
    });
    storage = vertx.createHttpServer().requestHandler(api).listen(0)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    Router router = Router.router(vertx);
    new BulkRenewOpenLoansResource(vertx.createHttpClient()).register(router);
    module = vertx.createHttpServer().requestHandler(router).listen(0)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  @AfterEach
  void cleanup() {
    vertx.close().toCompletionStage().toCompletableFuture().join();
    ClockUtil.setDefaultClock();
  }

  @Test
  void scheduledEndpointCreatesDefaultStartsAndCompletesPersistedJob() throws Exception {
    assertEquals(204, invoke("automatic-bulk-renewal"));
    await().untilAsserted(() -> assertEquals("COMPLETED", job.get().getString("status")));
    assertEquals(1, settingCreates.get());
    assertEquals(1, loansFetched.get());
    assertEquals(0, job.get().getInteger("processedLoans"));
    assertNotNull(job.get().getString("endedDate"));
  }

  @Test
  void manualAndScheduledEndpointsBothRespectPersistedActiveJobs() throws Exception {
    job.set(new JsonObject().put("id", UUID.randomUUID().toString()).put("status", "STOPPING"));
    assertEquals(400, invoke("bulk-renew-open-loans"));
    assertEquals(204, invoke("automatic-bulk-renewal"));
    assertEquals(0, loansFetched.get());
    assertEquals("STOPPING", job.get().getString("status"));
  }

  @Test
  void settingsFailureIsReturnedAndDoesNotDispatchLoans() throws Exception {
    settingsStatus = 500;
    assertEquals(500, invoke("automatic-bulk-renewal"));
    assertNull(job.get());
    assertEquals(0, loansFetched.get());
  }

  @Test
  void outsideWindowDoesNotCreateJobAndRetainsPersistedSetting() throws Exception {
    setting.set(new JsonObject().put("id", UUID.randomUUID().toString())
      .put("name", AutomaticRenewalWindow.SETTING_NAME)
      .put("value", new JsonObject().put("startTime", "05:00").put("endTime", "07:00")));
    assertEquals(204, invoke("automatic-bulk-renewal"));
    assertNull(job.get());
    assertEquals(0, settingCreates.get());
  }

  @Test
  void descriptorRegistersFiveMinuteTenantTimerAndStorageDependency() throws Exception {
    JsonObject descriptor = new JsonObject(Files.readString(
      Path.of("descriptors/ModuleDescriptor-template.json")));
    JsonObject timer = descriptor.getJsonArray("provides").stream().map(JsonObject.class::cast)
      .filter(api -> "_timer".equals(api.getString("id"))).findFirst().orElseThrow();
    JsonObject handler = timer.getJsonArray("handlers").stream().map(JsonObject.class::cast)
      .filter(route -> "/circulation/automatic-bulk-renewal".equals(route.getString("pathPattern")))
      .findFirst().orElseThrow();
    assertEquals("minute", handler.getString("unit"));
    assertEquals("5", handler.getString("delay"));
    assertTrue(handler.getJsonArray("modulePermissions")
      .contains("bulk-renewal-job-storage.bulk-renewal-jobs.item.put"));
    assertTrue(descriptor.getJsonArray("requires").stream().map(JsonObject.class::cast)
      .anyMatch(api -> "bulk-renewal-job-storage".equals(api.getString("id"))));
  }

  private int invoke(String path) throws Exception {
    return client.post(module.actualPort(), "localhost", "/circulation/" + path)
      .putHeader("X-Okapi-Tenant", "test")
      .putHeader("X-Okapi-Url", "http://localhost:" + storage.actualPort())
      .send().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).statusCode();
  }
}
