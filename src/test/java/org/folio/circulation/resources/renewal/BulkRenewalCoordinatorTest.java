package org.folio.circulation.resources.renewal;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.awaitility.Awaitility.await;
import static org.folio.circulation.support.results.CommonFailures.failedDueToServerError;
import static org.folio.circulation.support.results.Result.succeeded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.folio.circulation.domain.CirculationSetting;
import org.folio.circulation.infrastructure.storage.CirculationSettingsRepository;
import org.folio.circulation.infrastructure.storage.SettingsRepository;
import org.folio.circulation.infrastructure.storage.loans.BulkRenewalJobRepository;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.results.Result;
import org.folio.circulation.support.utils.ClockUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;

class BulkRenewalCoordinatorTest {
  private Vertx vertx;
  private CirculationSettingsRepository settings;
  private SettingsRepository tenantSettings;
  private MemoryJobs jobs;
  private AtomicReference<CirculationSetting> setting;
  private AtomicReference<BulkRenewalJobControl> control;
  private CompletableFuture<Result<Void>> running;
  private AtomicInteger launches;
  private BulkRenewalCoordinator coordinator;

  @BeforeEach
  void setup() {
    vertx = Vertx.vertx();
    settings = mock(CirculationSettingsRepository.class);
    tenantSettings = mock(SettingsRepository.class);
    jobs = new MemoryJobs();
    setting = new AtomicReference<>();
    control = new AtomicReference<>();
    running = new CompletableFuture<>();
    launches = new AtomicInteger();
    time("2026-11-25T02:00:00Z");
    when(settings.findByName(AutomaticRenewalWindow.SETTING_NAME))
      .thenAnswer(ignored -> Result.ofAsync(Optional.ofNullable(setting.get())));
    when(settings.create(any())).thenAnswer(invocation -> {
      CirculationSetting value = invocation.getArgument(0);
      setting.set(value);
      return Result.ofAsync(value);
    });
    when(tenantSettings.lookupRequiredTimeZone()).thenReturn(Result.ofAsync(ZoneOffset.UTC));
    coordinator = coordinator("tenant", vertx);
  }

  @AfterEach
  void cleanup() {
    running.complete(succeeded(null));
    try {
      await().until(() -> jobs.active().isEmpty() || jobs.failWrites);
    } finally {
      vertx.close().toCompletionStage().toCompletableFuture().join();
      ClockUtil.setDefaultClock();
    }
  }

  @Test
  void persistsDefaultAndUsesItInSameInvocation() {
    assertTrue(coordinator.invoke().join().value());
    assertEquals("00:00", setting.get().getValue().getString("startTime"));
    assertEquals("06:30", setting.get().getValue().getString("endTime"));
    verify(settings).create(any());
    assertEquals(1, launches.get());
    assertEquals("RUNNING", jobs.latest().getString("status"));
    assertNotNull(jobs.latest().getString("startedDate"));
  }

  @Test
  void doesNotStartOutsideWindowUsingTenantTimeZone() {
    when(tenantSettings.lookupRequiredTimeZone()).thenReturn(Result.ofAsync(ZoneId.of("Asia/Tokyo")));
    assertFalse(coordinator.invoke().join().value());
    assertTrue(jobs.all.isEmpty());
    assertEquals(0, launches.get());
  }

  @Test
  void concurrentInvocationsUseOneDefaultAndOneJob() {
    CompletableFuture<?>[] invocations = java.util.stream.IntStream.range(0, 20)
      .mapToObj(i -> coordinator("tenant", vertx).invoke()).toArray(CompletableFuture[]::new);
    CompletableFuture.allOf(invocations).join();
    assertEquals(1, launches.get());
    assertEquals(1, jobs.all.size());
    verify(settings).create(any());
  }

  @Test
  void uniqueSuccessorIdPreventsStartsOnIndependentModuleInstances() {
    Vertx second = Vertx.vertx();
    try {
      window("00:00", "06:30");
      var latestRead = new CompletableFuture<Result<JsonObject>>();
      jobs.latestRead = latestRead;
      var first = coordinator.invoke();
      var other = coordinator("tenant", second).invoke();
      await().until(() -> jobs.latestReads.get() == 2);
      latestRead.complete(succeeded(null));
      assertEquals(1, List.of(first.join().value(), other.join().value()).stream()
        .filter(Boolean::booleanValue).count());
      assertEquals(1, launches.get());
      assertEquals(1, jobs.all.size());
      running.complete(succeeded(null));
      await().until(() -> jobs.active().isEmpty());
    } finally {
      second.close().toCompletionStage().toCompletableFuture().join();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"RUNNING", "STOPPING"})
  void persistedActiveJobPreventsStart(String status) {
    jobs.create(new JsonObject().put("id", UUID.randomUUID().toString()).put("status", status));
    assertFalse(coordinator.invoke().join().value());
    assertEquals(0, launches.get());
    jobs.all.clear();
  }

  @Test
  void updatedWindowStopsActiveJobAndDrainsBeforeFinalizing() {
    assertTrue(coordinator.invoke().join().value());
    assertTrue(control.get().addEligible(3).join().succeeded());
    assertTrue(control.get().recordRenewal(true).join().succeeded());
    window("03:00", "04:00");
    assertFalse(coordinator.invoke().join().value());
    assertEquals("STOPPING", jobs.latest().getString("status"));
    assertFalse(control.get().canDispatch().join().value());
    // Work dispatched before the stop still finishes and contributes its statistics.
    assertTrue(control.get().recordRenewal(false).join().succeeded());
    assertEquals("STOPPING", jobs.latest().getString("status"));
    running.complete(succeeded(null));
    await().untilAsserted(() -> assertEquals("STOPPED", jobs.latest().getString("status")));
    assertEquals(3, jobs.latest().getInteger("totalEligibleLoans"));
    assertEquals(2, jobs.latest().getInteger("processedLoans"));
    assertEquals(1, jobs.latest().getInteger("successfulRenewals"));
    assertEquals(1, jobs.latest().getInteger("failedRenewals"));
    assertNotNull(jobs.latest().getString("endedDate"));
    assertEquals(BulkRenewalJobControl.WINDOW_CLOSED, jobs.latest().getString("reason"));
  }

  @Test
  void completesWithFinalStatisticsDespiteIndividualRenewalFailures() {
    coordinator.invoke().join();
    control.get().addEligible(2).join();
    control.get().recordRenewal(true).join();
    control.get().recordRenewal(false).join();
    running.complete(succeeded(null));
    await().untilAsserted(() -> assertEquals("COMPLETED", jobs.latest().getString("status")));
    assertEquals(2, jobs.latest().getInteger("processedLoans"));
    assertNotNull(jobs.latest().getString("endedDate"));
  }

  @Test
  void processingFailurePersistsFailedStatusAndReason() {
    coordinator.invoke().join();
    running.completeExceptionally(new IllegalStateException("loan storage unavailable"));
    await().untilAsserted(() -> assertEquals("FAILED", jobs.latest().getString("status")));
    assertTrue(jobs.latest().getString("reason").contains("loan storage unavailable"));
    assertNotNull(jobs.latest().getString("endedDate"));
  }

  @Test
  void statusWriteFailureClosesGateAndLeavesStateForReconciliation() {
    coordinator.invoke().join();
    jobs.failWrites = true;
    window("04:00", "05:00");
    assertTrue(coordinator.invoke().join().failed());
    assertFalse(control.get().canDispatch().join().value());
  }

  @Test
  void statisticsWriteFailureClosesGateAndDoesNotAttemptFinalOverwrite() {
    coordinator.invoke().join();
    jobs.failWrites = true;
    assertTrue(control.get().recordRenewal(true).join().failed());
    assertFalse(control.get().canDispatch().join().value());
    running.complete(succeeded(null));
    assertEquals("RUNNING", jobs.latest().getString("status"));
    assertEquals(1, jobs.writesAfterFailure.get());
  }

  @Test
  void invalidSettingsOrUnavailableTimezonePreventStart() {
    window("00:00", "00:00");
    assertTrue(coordinator.invoke().join().failed());
    window("00:00", "06:30");
    when(tenantSettings.lookupRequiredTimeZone()).thenReturn(completedFuture(
      failedDueToServerError("locale unavailable")));
    assertTrue(coordinator.invoke().join().failed());
    assertEquals(0, launches.get());
  }

  @Test
  void unavailableSettingsJobsOrDefaultCreationPreventStart() {
    when(settings.findByName(any())).thenReturn(completedFuture(failedDueToServerError("settings")));
    assertTrue(coordinator.invoke().join().failed());
    when(settings.findByName(any())).thenReturn(Result.ofAsync(Optional.empty()));
    when(settings.create(any())).thenReturn(completedFuture(failedDueToServerError("create")));
    assertTrue(coordinator.invoke().join().failed());
    window("00:00", "06:30");
    when(settings.findByName(any())).thenReturn(Result.ofAsync(Optional.of(setting.get())));
    jobs.failReads = true;
    assertTrue(coordinator.invoke().join().failed());
    assertEquals(0, launches.get());
  }

  @Test
  void reReadsDefaultsAfterAnotherInstanceWinsCreate() {
    when(settings.create(any())).thenAnswer(invocation -> {
      setting.set(invocation.getArgument(0));
      return completedFuture(failedDueToServerError("conflicting default"));
    });
    assertTrue(coordinator.invoke().join().value());
    assertEquals(1, launches.get());
  }

  @Test
  void followsSuccessorsWhenClockOrderingReturnsAnOlderCompletedJob() {
    coordinator.invoke().join();
    JsonObject first = jobs.latest();
    running.complete(succeeded(null));
    await().until(() -> jobs.active().isEmpty());
    coordinator.invoke().join();
    await().until(() -> jobs.active().isEmpty());
    jobs.latestRead = Result.ofAsync(first.put("status", "COMPLETED"));
    assertTrue(coordinator.invoke().join().value());
    await().until(() -> jobs.active().isEmpty());
    assertEquals(3, jobs.all.size());
    assertEquals(3, launches.get());
  }

  @Test
  void differentTenantsCanRunIndependently() {
    coordinator.invoke().join();
    MemoryJobs otherJobs = new MemoryJobs();
    var other = new BulkRenewalCoordinator("other", settings, tenantSettings, otherJobs,
      new BulkRenewalInvocationLock(vertx, "other"), (id, state) -> {
        launches.incrementAndGet();
        return running;
      });
    assertTrue(other.invoke().join().value());
    assertEquals(2, launches.get());
  }

  private BulkRenewalCoordinator coordinator(String tenant, Vertx owner) {
    return new BulkRenewalCoordinator(tenant, settings, tenantSettings, jobs,
      new BulkRenewalInvocationLock(owner, tenant), (id, state) -> {
        launches.incrementAndGet();
        control.set(state);
        return running;
      });
  }

  private void window(String start, String end) {
    setting.set(CirculationSetting.from(new JsonObject().put("id", UUID.randomUUID().toString())
      .put("name", AutomaticRenewalWindow.SETTING_NAME)
      .put("value", new JsonObject().put("startTime", start).put("endTime", end))));
  }

  private static void time(String instant) {
    ClockUtil.setClock(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
  }

  static class MemoryJobs extends BulkRenewalJobRepository {
    final List<JsonObject> all = new ArrayList<>();
    final AtomicInteger latestReads = new AtomicInteger();
    final AtomicInteger writesAfterFailure = new AtomicInteger();
    volatile boolean failWrites;
    volatile boolean failReads;
    volatile CompletableFuture<Result<JsonObject>> latestRead;

    MemoryJobs() {
      super(mock(Clients.class));
    }

    synchronized List<JsonObject> active() {
      return all.stream().filter(job -> List.of("RUNNING", "STOPPING")
        .contains(job.getString("status"))).map(JsonObject::copy).toList();
    }

    synchronized JsonObject latest() {
      return all.getLast().copy();
    }

    @Override
    public synchronized CompletableFuture<Result<List<JsonObject>>> findActive() {
      return failReads ? completedFuture(failedDueToServerError("job storage")) : Result.ofAsync(active());
    }

    @Override
    public synchronized CompletableFuture<Result<JsonObject>> findLatest() {
      latestReads.incrementAndGet();
      return latestRead != null ? latestRead : Result.ofAsync(all.isEmpty() ? null : latest());
    }

    @Override
    public synchronized CompletableFuture<Result<JsonObject>> create(JsonObject job) {
      if (all.stream().anyMatch(old -> old.getString("id").equals(job.getString("id")))) {
        return Result.ofAsync((JsonObject) null);
      }
      all.add(job.copy().put("_version", 1));
      return Result.ofAsync(latest());
    }

    @Override
    public synchronized CompletableFuture<Result<JsonObject>> find(String id) {
      return Result.ofAsync(all.stream().filter(job -> job.getString("id").equals(id))
        .findFirst().map(JsonObject::copy).orElse(null));
    }

    @Override
    public synchronized CompletableFuture<Result<JsonObject>> get(String id) {
      return failReads ? completedFuture(failedDueToServerError("job storage")) : Result.ofAsync(all.stream()
        .filter(job -> job.getString("id").equals(id)).findFirst().orElseThrow().copy());
    }

    @Override
    public synchronized CompletableFuture<Result<JsonObject>> update(JsonObject job) {
      if (failWrites) {
        writesAfterFailure.incrementAndGet();
        return completedFuture(failedDueToServerError("job state write failed"));
      }
      for (int i = 0; i < all.size(); i++) {
        if (all.get(i).getString("id").equals(job.getString("id"))) {
          assertEquals(all.get(i).getInteger("_version"), job.getInteger("_version"));
          JsonObject saved = job.copy().put("_version", job.getInteger("_version", 0) + 1);
          all.set(i, saved);
          return Result.ofAsync(saved.copy());
        }
      }
      throw new IllegalStateException("missing job");
    }
  }
}
