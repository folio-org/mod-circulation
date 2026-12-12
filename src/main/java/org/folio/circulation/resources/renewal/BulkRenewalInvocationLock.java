package org.folio.circulation.resources.renewal;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import org.folio.circulation.support.results.Result;

import io.vertx.core.Vertx;

/** Serializes short lifecycle operations, without holding a lock during renewal work. */
final class BulkRenewalInvocationLock {
  private final Vertx vertx;
  private final String name;

  BulkRenewalInvocationLock(Vertx vertx, String tenant) {
    this.vertx = vertx;
    this.name = "mod-circulation.bulk-renewal." + tenant;
  }

  <T> CompletableFuture<Result<T>> execute(Supplier<CompletableFuture<Result<T>>> action) {
    return vertx.sharedData().getLockWithTimeout(name, 60_000).toCompletionStage()
      .toCompletableFuture().thenCompose(lock -> {
        CompletableFuture<Result<T>> result;
        try {
          result = action.get();
        } catch (Exception exception) {
          lock.release();
          return CompletableFuture.failedFuture(exception);
        }
        return result.whenComplete((ignored, error) -> lock.release());
      });
  }
}
