package org.folio.circulation.resources.renewal;

import static org.folio.circulation.support.results.CommonFailures.failedDueToServerError;
import static org.folio.circulation.support.results.Result.emptyAsync;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.circulation.domain.CirculationSetting;
import org.folio.circulation.infrastructure.storage.CirculationSettingsRepository;
import org.folio.circulation.infrastructure.storage.SettingsRepository;
import org.folio.circulation.infrastructure.storage.loans.BulkRenewalJobRepository;
import org.folio.circulation.support.results.CommonFailures;
import org.folio.circulation.support.results.Result;
import org.folio.circulation.support.utils.ClockUtil;

import io.vertx.core.json.JsonObject;

/** Scheduled and manual starts share tenant coordination and persisted job lifecycle. */
class BulkRenewalCoordinator {
  private static final Logger log = LogManager.getLogger(BulkRenewalCoordinator.class);
  private static final Map<String, BulkRenewalJobControl> ACTIVE = new ConcurrentHashMap<>();
  private static final String DEFAULT_SETTING_ID = UUID.nameUUIDFromBytes(
    AutomaticRenewalWindow.SETTING_NAME.getBytes(StandardCharsets.UTF_8)).toString();
  private final CirculationSettingsRepository settings;
  private final SettingsRepository tenantSettings;
  private final BulkRenewalJobRepository jobs;
  private final BulkRenewalInvocationLock lock;
  private final JobRunner runner;
  private final String tenant;

  BulkRenewalCoordinator(String tenant, CirculationSettingsRepository settings,
    SettingsRepository tenantSettings, BulkRenewalJobRepository jobs,
    BulkRenewalInvocationLock lock, JobRunner runner) {
    this.tenant = tenant;
    this.settings = settings;
    this.tenantSettings = tenantSettings;
    this.jobs = jobs;
    this.lock = lock;
    this.runner = runner;
  }

  CompletableFuture<Result<Boolean>> invoke() {
    return lock.execute(() -> window().thenCompose(result -> result.after(window ->
      tenantSettings.lookupRequiredTimeZone().thenCompose(zone -> zone.after(timeZone ->
        evaluate(window.contains(ClockUtil.getZonedDateTime()
          .withZoneSameInstant(timeZone).toLocalTime())))))))
      .thenApply(result -> result.map(job -> {
        if (job == null) {
          return false;
        }
        start(job.getString("id"));
        return true;
      }))
      .exceptionally(CommonFailures::failedDueToServerError)
      .thenApply(result -> {
        if (result.failed()) {
          log.error("Automatic bulk renewal invocation failed tenant={} cause={}", tenant,
            result.cause());
        }
        return result;
      });
  }

  private CompletableFuture<Result<JsonObject>> evaluate(boolean insideWindow) {
    return jobs.findActive()
      .thenCompose(result -> result.after(active -> {
        if (insideWindow && active.isEmpty()) {
          return reserveJob();
        }
        if (!insideWindow && !active.isEmpty()) {
          return stop(active);
        }
        return emptyAsync();
      }));
  }

  private CompletableFuture<Result<JsonObject>> stop(List<JsonObject> active) {
    CompletableFuture<Result<Void>> stops = emptyAsync();
    for (JsonObject job : active) {
      BulkRenewalJobControl control = ACTIVE.get(key(job.getString("id")));
      if (control != null) {
        control.requestStop();
      }
      if ("RUNNING".equals(job.getString("status"))) {
        stops = stops.thenCompose(result -> result.after(ignored -> jobs.update(job
          .put("status", "STOPPING").put("reason", BulkRenewalJobControl.WINDOW_CLOSED))
          .thenApply(Result::mapEmpty)));
      }
    }
    return stops.thenApply(result -> result.map(ignored -> null));
  }

  private CompletableFuture<Result<JsonObject>> reserveJob() {
    return jobs.findLatest().thenCompose(result -> result.after(this::reserveAfter));
  }

  private CompletableFuture<Result<JsonObject>> reserveAfter(JsonObject previous) {
    if (previous != null && Set.of("RUNNING", "STOPPING").contains(previous.getString("status"))) {
      return emptyAsync();
    }
    // Every completed job has exactly one successor. A unique storage ID makes
    // concurrent starts on separate module instances race on the same POST.
    String predecessor = previous == null ? "initial" : previous.getString("id");
    String id = UUID.nameUUIDFromBytes(("automatic-renewal:" + predecessor)
      .getBytes(StandardCharsets.UTF_8)).toString();
    // Follow existing successors if equal timestamps or clock skew made the sorted
    // collection return an older record. Only a missing successor can be created.
    return jobs.find(id).thenCompose(result -> result.after(next -> next == null
      ? jobs.create(newJob(id)) : reserveAfter(next)));
  }

  private CompletableFuture<Result<AutomaticRenewalWindow>> window() {
    return settings.findByName(AutomaticRenewalWindow.SETTING_NAME)
      .thenCompose(result -> result.after(setting -> {
        if (setting.isPresent()) {
          return Result.ofAsync(() -> AutomaticRenewalWindow.from(setting.get().getValue()));
        }
        CirculationSetting defaults = CirculationSetting.from(new JsonObject()
          .put("id", DEFAULT_SETTING_ID).put("name", AutomaticRenewalWindow.SETTING_NAME)
          .put("value", new JsonObject().put("startTime", "00:00").put("endTime", "06:30")));
        return settings.create(defaults).thenCompose(created -> {
          if (created.succeeded()) {
            return Result.ofAsync(() -> AutomaticRenewalWindow.from(created.value().getValue()));
          }
          // Another module instance may have created the deterministic default ID.
          // Re-read storage; never fall back to unpersisted defaults after a failure.
          return settings.findByName(AutomaticRenewalWindow.SETTING_NAME)
            .thenApply(found -> found.next(value -> value.isPresent()
              ? Result.of(() -> AutomaticRenewalWindow.from(value.get().getValue()))
              : Result.failed(created.cause())));
        });
      }));
  }

  private void start(String id) {
    BulkRenewalJobControl control = new BulkRenewalJobControl(id, jobs, lock);
    ACTIVE.put(key(id), control);
    CompletableFuture<Result<Void>> processing;
    try {
      processing = runner.run(id, control);
    } catch (Exception exception) {
      processing = CompletableFuture.completedFuture(failedDueToServerError(exception));
    }
    processing.exceptionally(CommonFailures::failedDueToServerError)
      .thenCompose(outcome -> {
        if (outcome.failed()) {
          log.error("Bulk renewal processing failed jobId={} cause={}", id, outcome.cause());
        }
        return control.finish(outcome);
      }).whenComplete((result, error) -> {
        ACTIVE.remove(key(id), control);
        if (error != null || result.failed()) {
          log.error("Bulk renewal final persistence failed jobId={} cause={}", id,
            error != null ? error : result.cause());
        }
      });
  }

  private String key(String id) {
    return tenant + ":" + id;
  }

  private static JsonObject newJob(String id) {
    return new JsonObject().put("id", id).put("status", "RUNNING")
      .put("startedDate", ClockUtil.getZonedDateTime().toInstant().toString())
      .put("totalEligibleLoans", 0).put("processedLoans", 0)
      .put("successfulRenewals", 0).put("failedRenewals", 0);
  }

  @FunctionalInterface
  interface JobRunner {
    CompletableFuture<Result<Void>> run(String id, BulkRenewalJobControl control);
  }
}
