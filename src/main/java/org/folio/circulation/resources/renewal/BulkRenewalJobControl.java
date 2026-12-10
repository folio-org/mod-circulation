package org.folio.circulation.resources.renewal;

import static org.folio.circulation.support.results.CommonFailures.failedDueToServerError;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.circulation.infrastructure.storage.loans.BulkRenewalJobRepository;
import org.folio.circulation.support.results.CommonFailures;
import org.folio.circulation.support.results.Result;
import org.folio.circulation.support.utils.ClockUtil;

import io.vertx.core.json.JsonObject;

/** One job's dispatch gate and durable progress. All renewals are drained before finish. */
class BulkRenewalJobControl {
  static final String WINDOW_CLOSED = "Automatic renewal time window closed";
  private static final Logger log = LogManager.getLogger(BulkRenewalJobControl.class);
  private final String id;
  private final BulkRenewalJobRepository repository;
  private final BulkRenewalInvocationLock lock;
  private volatile boolean stopping;
  private volatile boolean persistenceFailed;
  private int eligible;
  private int processed;
  private int successful;
  private int failed;

  BulkRenewalJobControl(String id, BulkRenewalJobRepository repository,
    BulkRenewalInvocationLock lock) {
    this.id = id;
    this.repository = repository;
    this.lock = lock;
  }

  void requestStop() {
    stopping = true;
  }

  CompletableFuture<Result<Boolean>> canDispatch() {
    if (stopping || persistenceFailed) {
      return Result.ofAsync(false);
    }
    return observe(lock.execute(() -> repository.get(id)))
      .thenApply(result -> result.map(job -> {
        if (!"RUNNING".equals(job.getString("status"))) {
          stopping = true;
        }
        return !stopping;
      }));
  }

  CompletableFuture<Result<Void>> addEligible(int count) {
    eligible += count;
    return save(job -> {});
  }

  CompletableFuture<Result<Void>> recordRenewal(boolean renewed) {
    processed++;
    if (renewed) {
      successful++;
    } else {
      failed++;
    }
    return save(job -> {});
  }

  CompletableFuture<Result<Void>> finish(Result<Void> outcome) {
    if (persistenceFailed) {
      return CompletableFuture.completedFuture(failedDueToServerError(
        new IllegalStateException("Bulk renewal job persistence failed: " + id)));
    }
    return save(job -> {
      boolean stopped = stopping || "STOPPING".equals(job.getString("status"));
      String status = stopped ? "STOPPED" : "COMPLETED";
      if (outcome.failed()) {
        status = "FAILED";
        job.put("reason", outcome.cause().toString());
      } else if (stopped) {
        job.put("reason", WINDOW_CLOSED);
      }
      job.put("status", status)
        .put("endedDate", ClockUtil.getZonedDateTime().toInstant().toString());
    });
  }

  private CompletableFuture<Result<Void>> save(Consumer<JsonObject> change) {
    return observe(lock.execute(() -> repository.get(id)
      .thenCompose(result -> result.after(job -> {
        job.put("totalEligibleLoans", eligible).put("processedLoans", processed)
          .put("successfulRenewals", successful).put("failedRenewals", failed);
        change.accept(job);
        return repository.update(job);
      })))).thenApply(Result::mapEmpty);
  }

  private <T> CompletableFuture<Result<T>> observe(CompletableFuture<Result<T>> operation) {
    return operation.exceptionally(CommonFailures::failedDueToServerError)
      .thenApply(result -> {
        if (result.failed()) {
          persistenceFailed = true;
          stopping = true;
          log.error("Bulk renewal job persistence failed; stopping dispatch jobId={} cause={}",
            id, result.cause());
        }
        return result;
      });
  }
}
