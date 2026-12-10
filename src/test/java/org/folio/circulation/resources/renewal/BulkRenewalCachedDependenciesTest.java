package org.folio.circulation.resources.renewal;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.support.results.Result.succeeded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.folio.circulation.domain.configuration.TlrSettingsConfiguration;
import org.folio.circulation.domain.policy.LoanPolicy;
import org.folio.circulation.support.results.CommonFailures;
import org.folio.circulation.support.results.Result;
import org.junit.jupiter.api.Test;

import api.support.builders.LoanPolicyBuilder;

class BulkRenewalCachedDependenciesTest {

  @Test
  void shouldFetchLoanPolicyOnlyOncePerPolicyId() {
    var lookups = new AtomicInteger();
    var policy = loanPolicy(UUID.randomUUID());
    var dependencies = dependencies();
    Function<String, CompletableFuture<Result<LoanPolicy>>> fetcher = id -> {
      lookups.incrementAndGet();
      return completedFuture(succeeded(policy));
    };

    var first = dependencies.getLoanPolicy(policy.getId(), fetcher).join();
    var second = dependencies.getLoanPolicy(policy.getId(), fetcher).join();

    assertEquals(1, lookups.get());
    assertSame(policy, first.value());
    assertSame(policy, second.value());
  }

  @Test
  void shouldFetchLoanPolicySeparatelyForDifferentPolicyIds() {
    var lookups = new AtomicInteger();
    var dependencies = dependencies();
    Function<String, CompletableFuture<Result<LoanPolicy>>> fetcher = id -> {
      lookups.incrementAndGet();
      return completedFuture(succeeded(loanPolicy(UUID.fromString(id))));
    };

    dependencies.getLoanPolicy(UUID.randomUUID().toString(), fetcher).join();
    dependencies.getLoanPolicy(UUID.randomUUID().toString(), fetcher).join();

    assertEquals(2, lookups.get());
  }

  @Test
  void shouldShareInFlightFetchBetweenConcurrentCallers() {
    var lookups = new AtomicInteger();
    var policy = loanPolicy(UUID.randomUUID());
    var pending = new CompletableFuture<Result<LoanPolicy>>();
    var dependencies = dependencies();
    Function<String, CompletableFuture<Result<LoanPolicy>>> fetcher = id -> {
      lookups.incrementAndGet();
      return pending;
    };

    var first = dependencies.getLoanPolicy(policy.getId(), fetcher);
    var second = dependencies.getLoanPolicy(policy.getId(), fetcher);
    pending.complete(succeeded(policy));

    assertEquals(1, lookups.get());
    assertSame(policy, first.join().value());
    assertSame(policy, second.join().value());
  }

  @Test
  void shouldReturnUnknownPolicyWithoutFetchingWhenPolicyIdIsNull() {
    var lookups = new AtomicInteger();

    var result = dependencies().getLoanPolicy(null, id -> {
      lookups.incrementAndGet();
      return completedFuture(succeeded(loanPolicy(UUID.randomUUID())));
    }).join();

    assertTrue(result.succeeded());
    assertNull(result.value().getId());
    assertEquals(0, lookups.get());
  }

  @Test
  void shouldRetryFetchAfterFailedResultAndThenCacheSuccess() {
    var lookups = new AtomicInteger();
    var policy = loanPolicy(UUID.randomUUID());
    var dependencies = dependencies();
    Function<String, CompletableFuture<Result<LoanPolicy>>> fetcher = id ->
      lookups.incrementAndGet() == 1
        ? completedFuture(CommonFailures.<LoanPolicy>failedDueToServerError("storage down"))
        : completedFuture(succeeded(policy));

    var failed = dependencies.getLoanPolicy(policy.getId(), fetcher).join();
    var retried = dependencies.getLoanPolicy(policy.getId(), fetcher).join();
    var cached = dependencies.getLoanPolicy(policy.getId(), fetcher).join();

    assertTrue(failed.failed());
    assertSame(policy, retried.value());
    assertSame(policy, cached.value());
    assertEquals(2, lookups.get());
  }

  @Test
  void shouldRetryFetchAfterExceptionallyCompletedFuture() {
    var lookups = new AtomicInteger();
    var policy = loanPolicy(UUID.randomUUID());
    var dependencies = dependencies();
    Function<String, CompletableFuture<Result<LoanPolicy>>> fetcher = id -> {
      if (lookups.incrementAndGet() == 1) {
        return CompletableFuture.failedFuture(new IllegalStateException("boom"));
      }
      return completedFuture(succeeded(policy));
    };

    var first = dependencies.getLoanPolicy(policy.getId(), fetcher);
    assertTrue(first.isCompletedExceptionally());

    var retried = dependencies.getLoanPolicy(policy.getId(), fetcher).join();

    assertSame(policy, retried.value());
    assertEquals(2, lookups.get());
  }

  @Test
  void shouldRetryOnNextCallWhenPendingFetchFailsAsynchronously() {
    var lookups = new AtomicInteger();
    var policy = loanPolicy(UUID.randomUUID());
    var pending = new CompletableFuture<Result<LoanPolicy>>();
    var dependencies = dependencies();
    Function<String, CompletableFuture<Result<LoanPolicy>>> fetcher = id ->
      lookups.incrementAndGet() == 1
        ? pending
        : completedFuture(succeeded(policy));

    var chained = dependencies.getLoanPolicy(policy.getId(), fetcher)
      .thenCompose(first -> dependencies.getLoanPolicy(policy.getId(), fetcher));
    pending.complete(CommonFailures.<LoanPolicy>failedDueToServerError("storage down"));

    assertSame(policy, chained.join().value());
    assertEquals(2, lookups.get());
  }

  private BulkRenewalCachedDependencies dependencies() {
    return new BulkRenewalCachedDependencies(
      () -> completedFuture(succeeded(TlrSettingsConfiguration.defaultSettings())),
      () -> completedFuture(succeeded(ZoneId.of("UTC"))));
  }

  private LoanPolicy loanPolicy(UUID policyId) {
    return LoanPolicy.from(new LoanPolicyBuilder().withId(policyId).create());
  }
}
