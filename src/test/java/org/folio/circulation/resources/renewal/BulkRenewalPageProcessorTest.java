package org.folio.circulation.resources.renewal;

import static java.util.UUID.randomUUID;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.domain.policy.Period.days;
import static org.folio.circulation.domain.policy.Period.hours;
import static org.folio.circulation.resources.handlers.error.CirculationErrorType.USER_IS_BLOCKED_MANUALLY;
import static org.folio.circulation.resources.renewal.BulkRenewalChunkedFetchSupport.ITEM_ID_CHUNK_SIZE;
import static org.folio.circulation.support.results.CommonFailures.failedDueToServerError;
import static org.folio.circulation.support.ValidationErrorFailure.singleValidationError;
import static org.folio.circulation.support.results.Result.failed;
import static org.folio.circulation.support.results.Result.succeeded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.folio.circulation.domain.AutomatedPatronBlocks;
import org.folio.circulation.domain.Item;
import org.folio.circulation.domain.ItemStatus;
import org.folio.circulation.domain.Loan;
import org.folio.circulation.domain.MultipleRecords;
import org.folio.circulation.domain.Request;
import org.folio.circulation.domain.RequestQueue;
import org.folio.circulation.domain.RequestStatus;
import org.folio.circulation.domain.User;
import org.folio.circulation.domain.configuration.TlrSettingsConfiguration;
import org.folio.circulation.domain.policy.LoanPolicy;
import org.folio.circulation.domain.policy.NoFixedDueDateSchedules;
import org.folio.circulation.domain.policy.Period;
import org.folio.circulation.domain.policy.FixedDueDateSchedules;
import org.folio.circulation.domain.policy.OverdueFinePolicy;
import org.folio.circulation.domain.validation.Validator;
import org.folio.circulation.rules.AppliedRuleConditions;
import org.folio.circulation.resources.context.RenewalContext;
import org.folio.circulation.resources.handlers.error.CirculationErrorHandler;
import org.folio.circulation.resources.handlers.error.OverridingErrorHandler;
import org.folio.circulation.support.ErrorCode;
import org.folio.circulation.support.ServerErrorFailure;
import org.folio.circulation.support.ValidationErrorFailure;
import org.folio.circulation.support.http.OkapiPermissions;
import org.folio.circulation.support.http.server.ValidationError;
import org.folio.circulation.support.results.Result;
import org.junit.jupiter.api.Test;

import api.support.builders.LoanBuilder;
import api.support.builders.LoanPolicyBuilder;
import api.support.builders.RequestBuilder;
import api.support.builders.TlrSettingsConfigurationBuilder;
import api.support.builders.UserBuilder;
import api.support.builders.FixedDueDateSchedulesBuilder;
import api.support.builders.FixedDueDateSchedule;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.folio.circulation.services.EventPublisher;

class BulkRenewalPageProcessorTest {

  @Test
  void shouldFetchTimeZoneAndTlrSettingsOnlyOnceAcrossPages() {
    var tlrLookups = new AtomicInteger();
    var timeZoneLookups = new AtomicInteger();
    var tlrSettings = TlrSettingsConfiguration.from(
      new TlrSettingsConfigurationBuilder()
        .withTitleLevelRequestsFeatureEnabled(true)
        .create());
    var timeZone = ZoneId.of("America/Chicago");

    var dependencies = new BulkRenewalCachedDependencies(
      () -> {
        tlrLookups.incrementAndGet();
        return completedFuture(succeeded(tlrSettings));
      },
      () -> {
        timeZoneLookups.incrementAndGet();
        return completedFuture(succeeded(timeZone));
      });

    assertSame(tlrSettings, dependencies.getTlrSettings().join().value());
    assertSame(timeZone, dependencies.getTimeZone().join().value());
    assertSame(tlrSettings, dependencies.getTlrSettings().join().value());
    assertSame(timeZone, dependencies.getTimeZone().join().value());

    assertEquals(1, tlrLookups.get());
    assertEquals(1, timeZoneLookups.get());
  }

  @Test
  void shouldReuseLoanPoliciesAcrossPagesWhenIdsRepeat() {
    var loanPolicyLookups = new AtomicInteger();
    var policyId = randomUUID();
    var loanPolicy = loanPolicy(policyId, new AppliedRuleConditions(false, false, false));
    var dependencies = new BulkRenewalCachedDependencies(
      () -> completedFuture(succeeded(TlrSettingsConfiguration.defaultSettings())),
      () -> completedFuture(succeeded(ZoneId.of("UTC"))));

    assertSame(loanPolicy, dependencies.getLoanPolicy(policyId.toString(),
      ignoredId -> {
        loanPolicyLookups.incrementAndGet();
        return completedFuture(succeeded(loanPolicy));
      }).join().value());

    assertSame(loanPolicy, dependencies.getLoanPolicy(policyId.toString(),
      ignoredId -> {
        loanPolicyLookups.incrementAndGet();
        return completedFuture(succeeded(loanPolicy));
      }).join().value());

    assertEquals(1, loanPolicyLookups.get());
  }

  @Test
  void shouldReuseOverdueFinePoliciesAcrossPagesWhenIdsRepeat() {
    var overduePolicyLookups = new AtomicInteger();
    var policyId = randomUUID().toString();
    var overdueFinePolicy = OverdueFinePolicy.unknown(policyId);

    var dependencies = new BulkRenewalCachedDependencies(
      () -> completedFuture(succeeded(TlrSettingsConfiguration.defaultSettings())),
      () -> completedFuture(succeeded(ZoneId.of("UTC"))));

    assertSame(overdueFinePolicy, dependencies.getOverdueFinePolicy(policyId, ignored -> {
      overduePolicyLookups.incrementAndGet();
      return completedFuture(succeeded(overdueFinePolicy));
    }).join().value());

    assertSame(overdueFinePolicy, dependencies.getOverdueFinePolicy(policyId, ignored -> {
      overduePolicyLookups.incrementAndGet();
      return completedFuture(succeeded(overdueFinePolicy));
    }).join().value());

    assertEquals(1, overduePolicyLookups.get());
  }

  @Test
  void shouldBuildRequestQueuesFromBatchedRequestLookupsInsteadOfCallingQueueRepositoryPerLoan() {
    var itemRequestLookups = new AtomicInteger();
    var instanceRequestLookups = new AtomicInteger();

    var instanceIdOne = randomUUID();
    var instanceIdTwo = randomUUID();
    var itemIdOne = randomUUID();
    var itemIdTwo = randomUUID();

    var firstLoan = loan(randomUUID(), itemIdOne, instanceIdOne);
    var secondLoan = loan(randomUUID(), itemIdTwo, instanceIdTwo);

    var openRequests = List.of(
      itemLevelRequest(randomUUID(), itemIdOne, instanceIdOne, 2),
      itemLevelRequest(randomUUID(), itemIdOne, instanceIdOne, 1),
      itemLevelRequest(randomUUID(), itemIdTwo, instanceIdTwo, 1));

    var lookup = new BulkRenewalRequestQueueLookup(
      itemIds -> {
        itemRequestLookups.incrementAndGet();
        assertEquals(Set.of(itemIdOne.toString(), itemIdTwo.toString()), Set.copyOf(itemIds));
        return completedFuture(succeeded(openRequests));
      },
      instanceIds -> {
        instanceRequestLookups.incrementAndGet();
        return completedFuture(succeeded(List.of()));
      });

    var result = lookup.lookupByLoanId(
      List.of(firstLoan, secondLoan), TlrSettingsConfiguration.defaultSettings()).join();

    assertTrue(result.succeeded());
    assertEquals(1, itemRequestLookups.get());
    assertEquals(0, instanceRequestLookups.get());
    assertEquals(List.of(1, 2), queuePositions(result.value().get(firstLoan.getId())));
    assertEquals(List.of(1), queuePositions(result.value().get(secondLoan.getId())));
  }

  @Test
  void shouldKeepAwaitingDeliveryRequestsInAssembledQueue() {
    var instanceId = randomUUID();
    var itemId = randomUUID();
    var loan = loan(randomUUID(), itemId, instanceId);

    var openRequests = List.of(
      itemLevelRequest(randomUUID(), itemId, instanceId, 1,
        RequestBuilder.OPEN_AWAITING_DELIVERY),
      itemLevelRequest(randomUUID(), itemId, instanceId, 2));

    var lookup = new BulkRenewalRequestQueueLookup(
      itemIds -> completedFuture(succeeded(openRequests)),
      instanceIds -> completedFuture(succeeded(List.of())));

    var result = lookup.lookupByLoanId(
      List.of(loan), TlrSettingsConfiguration.defaultSettings()).join();

    assertTrue(result.succeeded());
    assertEquals(List.of(
      RequestStatus.OPEN_AWAITING_DELIVERY,
      RequestStatus.OPEN_NOT_YET_FILLED), queueStatuses(result.value().get(loan.getId())));
  }

  @Test
  void shouldBuildTitleLevelQueuesFromBatchedInstanceRequestLookupsWhenTlrEnabled() {
    var itemRequestLookups = new AtomicInteger();
    var instanceRequestLookups = new AtomicInteger();

    var sharedInstanceId = randomUUID();
    var itemIdOne = randomUUID();
    var itemIdTwo = randomUUID();

    var firstLoan = loan(randomUUID(), itemIdOne, sharedInstanceId);
    var secondLoan = loan(randomUUID(), itemIdTwo, sharedInstanceId);

    var openRequests = List.of(
      titleLevelRequest(randomUUID(), sharedInstanceId, 1),
      itemLevelRequest(randomUUID(), itemIdOne, sharedInstanceId, 2),
      itemLevelRequest(randomUUID(), itemIdTwo, sharedInstanceId, 3));

    var lookup = new BulkRenewalRequestQueueLookup(
      itemIds -> {
        itemRequestLookups.incrementAndGet();
        return completedFuture(succeeded(List.of()));
      },
      instanceIds -> {
        instanceRequestLookups.incrementAndGet();
        assertEquals(Set.of(sharedInstanceId.toString()), Set.copyOf(instanceIds));
        return completedFuture(succeeded(openRequests));
      });

    var tlrSettings = TlrSettingsConfiguration.from(
      new TlrSettingsConfigurationBuilder()
        .withTitleLevelRequestsFeatureEnabled(true)
        .create());

    var result = lookup.lookupByLoanId(
      List.of(firstLoan, secondLoan), tlrSettings).join();

    assertTrue(result.succeeded());
    assertEquals(0, itemRequestLookups.get());
    assertEquals(1, instanceRequestLookups.get());
    assertEquals(List.of(1, 2, 3), queuePositions(result.value().get(firstLoan.getId())));
    assertEquals(List.of(1, 2, 3), queuePositions(result.value().get(secondLoan.getId())));
  }

  @Test
  void shouldChunkOversizedItemRequestLookups() {
    var chunkSize = ITEM_ID_CHUNK_SIZE;
    var loanCount = chunkSize * 2 + 5;
    List<Loan> loans = new ArrayList<>();
    Set<String> expectedItemIds = new HashSet<>();
    List<Set<String>> seenItemIdBatches = new ArrayList<>();
    var instanceRequestLookups = new AtomicInteger();

    for (int index = 0; index < loanCount; index++) {
      var itemId = randomUUID();
      var instanceId = randomUUID();
      loans.add(loan(randomUUID(), itemId, instanceId));
      expectedItemIds.add(itemId.toString());
    }

    var lookup = new BulkRenewalRequestQueueLookup(
      itemIds -> {
        seenItemIdBatches.add(Set.copyOf(itemIds));
        return completedFuture(succeeded(List.of()));
      },
      instanceIds -> {
        instanceRequestLookups.incrementAndGet();
        return completedFuture(succeeded(List.of()));
      });

    var result = lookup.lookupByLoanId(
      loans, TlrSettingsConfiguration.defaultSettings()).join();

    assertTrue(result.succeeded());
    assertEquals((loanCount + chunkSize - 1) / chunkSize, seenItemIdBatches.size());
    assertTrue(seenItemIdBatches.stream().allMatch(batch -> batch.size() <= chunkSize));
    assertEquals(expectedItemIds, seenItemIdBatches.stream()
      .flatMap(Set::stream)
      .collect(Collectors.toSet()));
    assertEquals(0, instanceRequestLookups.get());
  }

  @Test
  void shouldChunkOversizedInstanceRequestLookupsWhenTlrEnabled() {
    var chunkSize = ITEM_ID_CHUNK_SIZE;
    var loanCount = chunkSize * 2 + 5;
    List<Loan> loans = new ArrayList<>();
    Set<String> expectedInstanceIds = new HashSet<>();
    List<Set<String>> seenInstanceIdBatches = new ArrayList<>();
    var itemRequestLookups = new AtomicInteger();

    for (int index = 0; index < loanCount; index++) {
      var itemId = randomUUID();
      var instanceId = randomUUID();
      loans.add(loan(randomUUID(), itemId, instanceId));
      expectedInstanceIds.add(instanceId.toString());
    }

    var lookup = new BulkRenewalRequestQueueLookup(
      itemIds -> {
        itemRequestLookups.incrementAndGet();
        return completedFuture(succeeded(List.of()));
      },
      instanceIds -> {
        seenInstanceIdBatches.add(Set.copyOf(instanceIds));
        return completedFuture(succeeded(List.of()));
      });

    var tlrSettings = TlrSettingsConfiguration.from(
      new TlrSettingsConfigurationBuilder()
        .withTitleLevelRequestsFeatureEnabled(true)
        .create());

    var result = lookup.lookupByLoanId(loans, tlrSettings).join();

    assertTrue(result.succeeded());
    assertEquals((loanCount + chunkSize - 1) / chunkSize, seenInstanceIdBatches.size());
    assertTrue(seenInstanceIdBatches.stream().allMatch(batch -> batch.size() <= chunkSize));
    assertEquals(expectedInstanceIds, seenInstanceIdBatches.stream()
      .flatMap(Set::stream)
      .collect(Collectors.toSet()));
    assertEquals(0, itemRequestLookups.get());
  }

  @Test
  void shouldEnrichPageUsingCachedSettingsPoliciesAndBatchedReads() {
    var tlrLookups = new AtomicInteger();
    var timeZoneLookups = new AtomicInteger();
    var itemLookups = new AtomicInteger();
    var userLookups = new AtomicInteger();
    var itemRequestLookups = new AtomicInteger();
    var policyResolutionLookups = new AtomicInteger();
    var loanPolicyLookups = new AtomicInteger();

    var policyId = randomUUID();
    var instanceIdOne = randomUUID();
    var instanceIdTwo = randomUUID();
    var itemIdOne = randomUUID();
    var itemIdTwo = randomUUID();
    var userIdOne = randomUUID();
    var userIdTwo = randomUUID();
    var conditions = new AppliedRuleConditions(true, false, true);
    var loanPolicy = loanPolicy(policyId, conditions);
    var timeZone = ZoneId.of("America/Chicago");

    var firstLoan = loan(randomUUID(), itemIdOne, instanceIdOne, userIdOne);
    var secondLoan = loan(randomUUID(), itemIdTwo, instanceIdTwo, userIdTwo);
    var firstUser = user(userIdOne);
    var secondUser = user(userIdTwo);

    var dependencies = new BulkRenewalCachedDependencies(
      () -> {
        tlrLookups.incrementAndGet();
        return completedFuture(succeeded(TlrSettingsConfiguration.defaultSettings()));
      },
      () -> {
        timeZoneLookups.incrementAndGet();
        return completedFuture(succeeded(timeZone));
      });

    var requestQueueLookup = new BulkRenewalRequestQueueLookup(
      itemIds -> {
        itemRequestLookups.incrementAndGet();
        assertEquals(Set.of(itemIdOne.toString(), itemIdTwo.toString()), Set.copyOf(itemIds));
        return completedFuture(succeeded(List.of()));
      },
      instanceIds -> completedFuture(succeeded(List.of())));

    var processor = pageProcessor(
      dependencies,
      itemIds -> {
        itemLookups.incrementAndGet();
        assertEquals(Set.of(itemIdOne.toString(), itemIdTwo.toString()), Set.copyOf(itemIds));
        return completedFuture(succeeded(new MultipleRecords<>(
          List.of(item(itemIdOne, instanceIdOne), item(itemIdTwo, instanceIdTwo)), 2)));
      },
      userIds -> {
        userLookups.incrementAndGet();
        assertEquals(Set.of(userIdOne.toString(), userIdTwo.toString()), Set.copyOf(userIds));
        return completedFuture(succeeded(Map.of(
          firstUser.getId(), firstUser,
          secondUser.getId(), secondUser)));
      },
      requestQueueLookup,
      loan -> {
        policyResolutionLookups.incrementAndGet();
        assertNotNull(loan.getItem());
        assertNotNull(loan.getUser());
        return dependencies.getLoanPolicy(policyId.toString(),
          ignoredId -> {
            loanPolicyLookups.incrementAndGet();
            return completedFuture(succeeded(loanPolicy));
          });
      },
      noOpRenewalCoordinator());

    var result = processor.processPage(
      page(firstLoan, secondLoan), "trigger-user", "job-1", 3).join();

    assertTrue(result.succeeded());
    assertEquals(1, tlrLookups.get());
    assertEquals(1, timeZoneLookups.get());
    assertEquals(1, itemLookups.get());
    assertEquals(1, userLookups.get());
    assertEquals(1, itemRequestLookups.get());
    assertEquals(2, policyResolutionLookups.get());
    assertEquals(1, loanPolicyLookups.get());
    assertEquals(2, result.value().successfulCount());
    assertEquals("trigger-user", result.value().triggeringUserId());
    assertEquals(timeZone, result.value().timeZone());
  }

  @Test
  void shouldSupplyFetchedItemBeforePolicyResolutionAndRenewalWhenLoanStartsWithoutItem() {
    var loanId = randomUUID();
    var itemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var policyResolutionLookups = new AtomicInteger();
    var renewalCoordinatorCalls = new AtomicInteger();

    var loan = loanWithoutItem(loanId, itemId, userId);
    var user = user(userId);

    assertNull(loan.getItem());

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(itemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      enrichedLoan -> {
        policyResolutionLookups.incrementAndGet();
        assertNotNull(enrichedLoan.getItem());
        assertEquals(itemId.toString(), enrichedLoan.getItem().getItemId());
        assertNotNull(enrichedLoan.getUser());

        return completedFuture(succeeded(renewableLoanPolicy(policyId, conditions)));
      },
      (context, errorHandler) -> {
        renewalCoordinatorCalls.incrementAndGet();
        assertNotNull(context.getLoan().getItem());
        assertEquals(itemId.toString(), context.getLoan().getItem().getItemId());
        return completedFuture(succeeded(context));
      });

    var result = processor.processPage(
      page(loan), "trigger-user", "job-enrich", 6).join();

    assertTrue(result.succeeded());
    assertEquals(1, policyResolutionLookups.get());
    assertEquals(1, renewalCoordinatorCalls.get());
    assertNotNull(result.value().successfulRenewalContexts().get(0).getLoan().getItem());
  }

  @Test
  void shouldContinueProcessingOtherLoansWhenOneLoanFailsValidation() {
    var blockedLoanId = randomUUID();
    var successfulLoanId = randomUUID();
    var blockedItemId = randomUUID();
    var successfulItemId = randomUUID();
    var blockedInstanceId = randomUUID();
    var successfulInstanceId = randomUUID();
    var blockedUserId = randomUUID();
    var successfulUserId = randomUUID();
    var blockedPolicyId = randomUUID();
    var successfulPolicyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var renewDate = ZonedDateTime.now();

    var blockedLoan = loan(blockedLoanId, blockedItemId, blockedInstanceId, blockedUserId)
      .changeDueDate(renewDate.plusDays(3));
    var successfulLoan = loan(successfulLoanId, successfulItemId, successfulInstanceId,
      successfulUserId).changeDueDate(renewDate.plusDays(5));

    var blockedPolicy = nonRenewableLoanPolicy(blockedPolicyId, conditions);
    var successfulPolicy = renewableLoanPolicy(successfulPolicyId, conditions);
    var blockedUser = user(blockedUserId);
    var successfulUser = user(successfulUserId);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(List.of(
        item(blockedItemId, blockedInstanceId), item(successfulItemId, successfulInstanceId)), 2))),
      userIds -> completedFuture(succeeded(Map.of(
        blockedUser.getId(), blockedUser,
        successfulUser.getId(), successfulUser))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(
        blockedLoan.getId().equals(loan.getId()) ? blockedPolicy : successfulPolicy)),
      regularRenewalCoordinator(renewDate));

    var result = processor.processPage(
      page(blockedLoan, successfulLoan), "trigger-user", "job-2", 4).join();

    assertTrue(result.succeeded());
    assertEquals(2, result.value().attemptedCount());
    assertEquals(1, result.value().successfulCount());
    assertEquals(1, result.value().failedCount());
    assertEquals(List.of(successfulLoanId.toString()), result.value().successfulLoans().stream()
      .map(Loan::getId)
      .toList());
    assertTrue(result.value().failedRenewalsByLoanId().get(blockedLoanId.toString())
      instanceof ValidationErrorFailure);
  }

  @Test
  void shouldPreserveSuccessfulLoanResultsAndFailureCountsInSamePage() {
    var blockedLoanId = randomUUID();
    var successfulLoanId = randomUUID();
    var blockedItemId = randomUUID();
    var successfulItemId = randomUUID();
    var blockedInstanceId = randomUUID();
    var successfulInstanceId = randomUUID();
    var blockedUserId = randomUUID();
    var successfulUserId = randomUUID();
    var blockedPolicyId = randomUUID();
    var successfulPolicyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var renewDate = ZonedDateTime.now();
    var originalDueDate = renewDate.plusDays(7);

    var blockedLoan = loan(blockedLoanId, blockedItemId, blockedInstanceId, blockedUserId)
      .changeDueDate(originalDueDate);
    var successfulLoan = loan(successfulLoanId, successfulItemId, successfulInstanceId,
      successfulUserId).changeDueDate(originalDueDate);

    var blockedPolicy = nonRenewableLoanPolicy(blockedPolicyId, conditions);
    var successfulPolicy = renewableLoanPolicy(successfulPolicyId, conditions);
    var blockedUser = user(blockedUserId);
    var successfulUser = user(successfulUserId);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(List.of(
        item(blockedItemId, blockedInstanceId), item(successfulItemId, successfulInstanceId)), 2))),
      userIds -> completedFuture(succeeded(Map.of(
        blockedUser.getId(), blockedUser,
        successfulUser.getId(), successfulUser))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(
        blockedLoan.getId().equals(loan.getId()) ? blockedPolicy : successfulPolicy)),
      regularRenewalCoordinator(renewDate));

    var result = processor.processPage(
      page(blockedLoan, successfulLoan), "trigger-user", "job-3", 5).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertEquals(1, result.value().failedCount());

    var renewedContext = result.value().successfulRenewalContexts().get(0);

    assertEquals("trigger-user", renewedContext.getLoggedInUserId());
    assertTrue(renewedContext.getLoan().getDueDate().isAfter(originalDueDate));
    assertEquals(1, renewedContext.getLoan().getRenewalCount());
  }

  @Test
  void shouldUseTriggeringUserAsActingUserInRenewalContexts() {
    var loanId = randomUUID();
    var itemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var user = user(userId);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(itemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(renewableLoanPolicy(policyId, conditions))),
      noOpRenewalCoordinator());

    var result = processor.processPage(
      page(loan(loanId, itemId, instanceId, userId)), "triggering-user", "job-4", 1).join();

    assertTrue(result.succeeded());
    assertEquals("triggering-user", result.value().successfulRenewalContexts().get(0)
      .getLoggedInUserId());
  }

  @Test
  void shouldFailInactiveUsersWithoutCountingRenewalSuccessful() {
    var loanId = randomUUID();
    var itemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var renewalCoordinatorCalls = new AtomicInteger();
    var inactiveUser = User.from(new UserBuilder()
      .withId(userId.toString())
      .inactive()
      .create());

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(itemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(inactiveUser.getId(), inactiveUser))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(renewableLoanPolicy(policyId, conditions))),
      (context, errorHandler) -> {
        renewalCoordinatorCalls.incrementAndGet();
        return completedFuture(succeeded(context));
      });

    var result = processor.processPage(
      page(loan(loanId, itemId, instanceId, userId)), "triggering-user", "job-5", 1).join();

    assertTrue(result.succeeded());
    assertEquals(0, result.value().successfulCount());
    assertEquals(1, result.value().failedCount());
    assertEquals(1, renewalCoordinatorCalls.get());
    var failure = (ValidationErrorFailure) result.value()
      .failedRenewalsByLoanId().get(loanId.toString());
    assertEquals("Cannot renew loan when user is inactive or expired",
      failure.getErrors().stream().findFirst().orElseThrow().getMessage());
  }

  @Test
  void shouldUnsetDueDateChangedByRecallWhenNoOpenRecallRemains() {
    var loanId = randomUUID();
    var itemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var user = user(userId);
    var recalledLoan = loan(loanId, itemId, instanceId, userId)
      .setDueDateChangedByRecall();

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(itemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(renewableLoanPolicy(policyId, conditions))),
      noOpRenewalCoordinator());

    var result = processor.processPage(
      page(recalledLoan), "triggering-user", "job-6", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertTrue(!result.value().successfulRenewalContexts().get(0).getLoan()
      .wasDueDateChangedByRecall());
  }

  @Test
  void shouldSkipLoanWithNullItemIdAndContinueProcessing() {
    var validLoanId = randomUUID();
    var invalidLoanId = randomUUID();
    var validItemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var user = user(userId);

    // One loan without item (null itemId scenario), one valid loan
    var invalidLoan = loanWithoutItem(invalidLoanId, null, userId);
    var validLoan = loan(validLoanId, validItemId, instanceId, userId);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(validItemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(renewableLoanPolicy(policyId, conditions))),
      noOpRenewalCoordinator());

    var result = processor.processPage(
      page(invalidLoan, validLoan), "trigger-user", "job-nullitem", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
    assertEquals(validLoanId.toString(),
      result.value().successfulRenewalContexts().get(0).getLoan().getId());
  }

  @Test
  void shouldSkipLoanWithItemNotFoundAndContinueProcessing() {
    var validLoanId = randomUUID();
    var missingItemLoanId = randomUUID();
    var validItemId = randomUUID();
    var missingItemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var user = user(userId);

    // Loan with itemId that doesn't come back from itemFetcher
    var missingItemLoan = loanWithoutItem(missingItemLoanId, missingItemId, userId);
    var validLoan = loan(validLoanId, validItemId, instanceId, userId);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> {
        // Only return the valid item, not the missing one
        assertEquals(Set.of(validItemId.toString(), missingItemId.toString()),
          Set.copyOf(itemIds));
        return completedFuture(succeeded(new MultipleRecords<>(
          List.of(item(validItemId, instanceId)), 1)));
      },
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(renewableLoanPolicy(policyId, conditions))),
      noOpRenewalCoordinator());

    var result = processor.processPage(
      page(missingItemLoan, validLoan), "trigger-user", "job-missingitem", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
    assertEquals(validLoanId.toString(),
      result.value().successfulRenewalContexts().get(0).getLoan().getId());
  }

  @Test
  void shouldReturnEmptySuccessWhenAllLoansHaveInvalidItems() {
    var loanIdOne = randomUUID();
    var loanIdTwo = randomUUID();
    var userId = randomUUID();
    var user = user(userId);

    // Both loans have no item data
    var loanOne = loanWithoutItem(loanIdOne, null, userId);
    var loanTwo = loanWithoutItem(loanIdTwo, null, userId);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(MultipleRecords.empty())),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> {
        // Should never be called
        throw new AssertionError("Policy resolver should not be called for invalid loans");
      },
      (context, errorHandler) -> {
        // Should never be called
        throw new AssertionError("Renewal coordinator should not be called for invalid loans");
      });

    var result = processor.processPage(
      page(loanOne, loanTwo), "trigger-user", "job-allinvalid", 1).join();

    assertTrue(result.succeeded());
    assertEquals(0, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
  }

  @Test
  void shouldNotCallPolicyResolverForInvalidLoans() {
    var validLoanId = randomUUID();
    var invalidLoanIdOne = randomUUID();
    var invalidLoanIdTwo = randomUUID();
    var validItemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var user = user(userId);

    var validLoan = loan(validLoanId, validItemId, instanceId, userId);
    var invalidLoanOne = loanWithoutItem(invalidLoanIdOne, null, userId);
    var invalidLoanTwo = loanWithoutItem(invalidLoanIdTwo, randomUUID(), userId);

    var policyResolverCalls = new AtomicInteger();

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(validItemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> {
        policyResolverCalls.incrementAndGet();
        assertEquals(validLoanId.toString(), loan.getId());
        return completedFuture(succeeded(renewableLoanPolicy(policyId, conditions)));
      },
      noOpRenewalCoordinator());

    var result = processor.processPage(
      page(invalidLoanOne, validLoan, invalidLoanTwo), "trigger-user", "job-mixed", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
    assertEquals(1, policyResolverCalls.get());
  }

  @Test
  void shouldRenewLoanWithFixedPolicy() {
    var loanId = randomUUID();
    var itemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var policyId = randomUUID();
    var scheduleId = randomUUID();
    var conditions = new AppliedRuleConditions(false, false, false);
    var user = user(userId);
    var originalDueDate = ZonedDateTime.now().plusDays(5);
    var renewDate = ZonedDateTime.now();
    var renewalDueDate = ZonedDateTime.now(ZoneOffset.UTC).plusDays(30);

    var loanToRenew = loan(loanId, itemId, instanceId, userId)
      .changeDueDate(originalDueDate);

    // Fixed policy with a schedule that covers today and sets due date 30 days out (UTC)
    var todayStart = ZonedDateTime.now(ZoneOffset.UTC).withHour(0).withMinute(0).withSecond(0).withNano(0);
    var todayEnd = ZonedDateTime.now(ZoneOffset.UTC).withHour(23).withMinute(59).withSecond(59).withNano(999999999);
    var fixedSchedule = new FixedDueDateSchedulesBuilder()
      .withId(scheduleId)
      .withName("Fixed schedule")
      .addSchedule(new FixedDueDateSchedule(todayStart, todayEnd, renewalDueDate))
      .create();

    var fixedPolicy = new LoanPolicy(new LoanPolicyBuilder()
      .withId(policyId)
      .fixed(scheduleId)
      .withAutomaticRenewal(true)
      .withFirstAutomaticRenewalAttemptDaysBeforeDueDate(365)
      .create(),
      FixedDueDateSchedules.from(fixedSchedule),
      new NoFixedDueDateSchedules(),
      conditions);

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(
        List.of(item(itemId, instanceId)), 1))),
      userIds -> completedFuture(succeeded(Map.of(user.getId(), user))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(fixedPolicy)),
      regularRenewalCoordinator(renewDate));

    var result = processor.processPage(
      page(loanToRenew), "trigger-user", "job-fixed", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
    var renewedLoan = result.value().successfulRenewalContexts().get(0).getLoan();
    assertEquals(loanId.toString(), renewedLoan.getId());
    // Verify the due date comes from the fixed schedule
    assertEquals(renewalDueDate.withNano(0), renewedLoan.getDueDate().withNano(0),
      "Renewed due date should match the fixed schedule's due date");
    // Renewal count should increment
    assertEquals(1, renewedLoan.getRenewalCount());
  }

  @Test
  void shouldDeferPreparedPatronBlockValidationErrors() {
    var loanId = randomUUID();
    var itemId = randomUUID();
    var instanceId = randomUUID();
    var userId = randomUUID();
    var user = user(userId);
    var context = RenewalContext.create(
        loan(loanId, itemId, instanceId, userId).withUser(user), new JsonObject(),
        "triggering-user")
      .withRequestQueue(new RequestQueue(List.of()));
    var errorHandler = new OverridingErrorHandler(null);
    var validator = new Validator<RenewalContext>(renewalContext ->
      completedFuture(failed(singleValidationError(
        new ValidationError("Patron blocked from renewing")))));

    var result = RenewalPreRenewalValidator
      .refuseWhenRenewalActionIsBlockedForPatron(validator, succeeded(context),
        errorHandler, USER_IS_BLOCKED_MANUALLY)
      .join();

    assertTrue(result.succeeded());

    var finalized = errorHandler.failWithValidationErrors(result.value());

    assertTrue(finalized.failed());
    var failure = (ValidationErrorFailure) finalized.cause();
    assertEquals("Patron blocked from renewing",
      failure.getErrors().stream().findFirst().orElseThrow().getMessage());
  }

  @Test
  void shouldFetchAutomatedPatronBlocksOncePerPageForDistinctPatrons() {
    var patronA = randomUUID();
    var patronB = randomUUID();
    var loans = List.of(renewableLoan(patronA), renewableLoan(patronA), renewableLoan(patronB));
    var fetchedIds = new CopyOnWriteArrayList<Collection<String>>();

    var processor = processorForLoans(loans, userIds -> {
      fetchedIds.add(List.copyOf(userIds));
      return noPatronBlocks().apply(userIds);
    }, new CopyOnWriteArrayList<>());

    var result = processor.processPage(page(loans.toArray(Loan[]::new)),
      "trigger-user", "job-blocks", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, fetchedIds.size());
    assertEquals(Set.of(patronA.toString(), patronB.toString()), new HashSet<>(fetchedIds.get(0)));
    assertEquals(2, fetchedIds.get(0).size());
    assertEquals(3, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
  }

  @Test
  void shouldRefuseEveryLoanOfBlockedPatronWithExistingAutomatedBlockError() {
    var blockedPatron = randomUUID();
    var freePatron = randomUUID();
    var blockedLoan1 = renewableLoan(blockedPatron);
    var blockedLoan2 = renewableLoan(blockedPatron);
    var freeLoan = renewableLoan(freePatron);

    var processor = processorForLoans(List.of(blockedLoan1, blockedLoan2, freeLoan),
      userIds -> completedFuture(Map.of(
        blockedPatron.toString(), succeeded(patronBlocks(patronBlock(false, true,
          "Patron has reached maximum allowed number of items charged out"))),
        freePatron.toString(), succeeded(new AutomatedPatronBlocks()))),
      new CopyOnWriteArrayList<>());

    var result = processor.processPage(page(blockedLoan1, blockedLoan2, freeLoan),
      "trigger-user", "job-blocked", 1).join();

    assertTrue(result.succeeded());
    assertEquals(List.of(freeLoan.getId()), result.value().successfulLoans().stream()
      .map(Loan::getId).toList());
    assertEquals(2, result.value().failedCount());

    for (Loan blockedLoan : List.of(blockedLoan1, blockedLoan2)) {
      var failure = (ValidationErrorFailure) result.value().failedRenewalsByLoanId()
        .get(blockedLoan.getId());
      var error = failure.getErrors().stream().findFirst().orElseThrow();

      assertEquals("Patron has reached maximum allowed number of items charged out",
        error.getMessage());
      assertEquals(ErrorCode.USER_IS_BLOCKED_AUTOMATICALLY, error.getCode());
    }
  }

  @Test
  void shouldContinueRenewalWhenPatronBlockDoesNotRestrictRenewals() {
    var patron = randomUUID();
    var loan = renewableLoan(patron);

    var processor = processorForLoans(List.of(loan),
      userIds -> completedFuture(Map.of(patron.toString(), succeeded(patronBlocks(
        patronBlock(true, false, "borrowing only"))))),
      new CopyOnWriteArrayList<>());

    var result = processor.processPage(page(loan), "trigger-user", "job-borrow-block", 1).join();

    assertTrue(result.succeeded());
    assertEquals(1, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
  }

  @Test
  void shouldSkipLoansOfPatronWhoseBlocksCouldNotBeEvaluatedAndContinueWithOthers() {
    var failedPatron = randomUUID();
    var okPatron = randomUUID();
    var failedLoan = renewableLoan(failedPatron);
    var okLoan = renewableLoan(okPatron);
    var coordinatedLoanIds = new CopyOnWriteArrayList<String>();

    var processor = processorForLoans(List.of(failedLoan, okLoan),
      userIds -> completedFuture(Map.of(
        failedPatron.toString(),
        Result.<AutomatedPatronBlocks>failed(new ServerErrorFailure("evaluation failed")),
        okPatron.toString(), succeeded(new AutomatedPatronBlocks()))),
      coordinatedLoanIds);

    var result = processor.processPage(page(failedLoan, okLoan),
      "trigger-user", "job-eval-failure", 1).join();

    assertTrue(result.succeeded());
    assertEquals(List.of(okLoan.getId()), result.value().successfulLoans().stream()
      .map(Loan::getId).toList());
    assertTrue(result.value().failedRenewalsByLoanId().get(failedLoan.getId())
      instanceof ServerErrorFailure);
    assertEquals(List.of(okLoan.getId()), coordinatedLoanIds);
  }

  @Test
  void shouldTreatPatronMissingFromBatchResultsAsEvaluationFailure() {
    var patron = randomUUID();
    var loan = renewableLoan(patron);
    var coordinatedLoanIds = new CopyOnWriteArrayList<String>();

    var processor = processorForLoans(List.of(loan),
      userIds -> completedFuture(Map.of()), coordinatedLoanIds);

    var result = processor.processPage(page(loan), "trigger-user", "job-missing", 1).join();

    assertTrue(result.succeeded());
    assertEquals(0, result.value().successfulCount());
    assertTrue(result.value().failedRenewalsByLoanId().get(loan.getId())
      instanceof ServerErrorFailure);
    assertTrue(coordinatedLoanIds.isEmpty());
  }

  @Test
  void shouldTreatAFailedFetcherFutureAsEvaluationFailureForEveryPatron() {
    var patron = randomUUID();
    var loan = renewableLoan(patron);

    var processor = processorForLoans(List.of(loan),
      userIds -> CompletableFuture.failedFuture(new IllegalStateException("boom")),
      new CopyOnWriteArrayList<>());

    var result = processor.processPage(page(loan), "trigger-user", "job-failed-future", 1).join();

    assertTrue(result.succeeded());
    assertEquals(0, result.value().successfulCount());
    assertEquals(1, result.value().failedCount());
  }

  @Test
  void shouldNotFetchAutomatedPatronBlocksWhenNoLoanIsEligible() {
    var patron = randomUUID();
    var loan = renewableLoan(patron);
    var fetcherCalls = new AtomicInteger();

    var processor = pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(List.of(), 0))),
      userIds -> completedFuture(succeeded(Map.of(patron.toString(), user(patron)))),
      userIds -> {
        fetcherCalls.incrementAndGet();
        return noPatronBlocks().apply(userIds);
      },
      emptyRequestQueueLookup(),
      ignoredLoan -> completedFuture(failed(new ServerErrorFailure("policy lookup failed"))),
      noOpRenewalCoordinator());

    var result = processor.processPage(page(loan), "trigger-user", "job-no-eligible", 1).join();

    assertTrue(result.succeeded());
    assertEquals(0, fetcherCalls.get());
  }

  @Test
  void shouldSkipShortTermLoanWithoutRenewalLogOrPatronBlockCheck() {
    var conditions = new AppliedRuleConditions(false, false, false);
    var shortTermUser = randomUUID();
    var longTermUser = randomUUID();
    var shortTermLoan = loan(randomUUID(), randomUUID(), randomUUID(), shortTermUser);
    var longTermLoan = loan(randomUUID(), randomUUID(), randomUUID(), longTermUser);
    var shortTermPolicy = renewableLoanPolicy(randomUUID(), hours(2), conditions);
    var longTermPolicy = renewableLoanPolicy(randomUUID(), days(10), conditions);
    var fetchedUserIds = new CopyOnWriteArrayList<Collection<String>>();
    var coordinatedLoanIds = new CopyOnWriteArrayList<String>();
    var eventPublisher = mock(EventPublisher.class);
    when(eventPublisher.publishAutomaticRenewalFailureLogEvent(any(), any(), any()))
      .thenReturn(completedFuture(succeeded(null)));
    var renewal = regularRenewalCoordinator(ZonedDateTime.now());
    var dataSources = new BulkRenewalPageProcessor.PageDataSources(defaultDependencies(),
      ids -> completedFuture(succeeded(new MultipleRecords<>(List.of(), 0))),
      userIds -> completedFuture(succeeded(Map.of(
        shortTermUser.toString(), user(shortTermUser),
        longTermUser.toString(), user(longTermUser)))),
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(
        loan.getId().equals(shortTermLoan.getId()) ? shortTermPolicy : longTermPolicy)));

    var processor = new BulkRenewalPageProcessor(dataSources,
      userIds -> {
        fetchedUserIds.add(List.copyOf(userIds));
        return completedFuture(userIds.stream().collect(Collectors.toMap(
          Function.identity(), ignored -> succeeded(new AutomatedPatronBlocks()))));
      },
      (context, errorHandler) -> {
        coordinatedLoanIds.add(context.getLoan().getId());
        return renewal.apply(context, errorHandler);
      },
      OkapiPermissions.empty(), new JsonObject(), eventPublisher);

    var result = processor.processPage(
      page(shortTermLoan, longTermLoan), "trigger-user", "job-short-term", 1).join();

    assertTrue(result.succeeded());
    assertEquals(List.of(longTermLoan.getId()), result.value().loans().stream()
      .map(Loan::getId).toList());
    assertEquals(List.of(longTermLoan.getId()), result.value().successfulLoans().stream()
      .map(Loan::getId).toList());
    assertEquals(0, result.value().failedCount());
    assertFalse(result.value().failedRenewalsByLoanId().containsKey(shortTermLoan.getId()));
    assertEquals(List.of(longTermLoan.getId()), coordinatedLoanIds);
    assertEquals(1, fetchedUserIds.size());
    assertEquals(Set.of(longTermUser.toString()), new HashSet<>(fetchedUserIds.get(0)));
    verify(eventPublisher, never()).publishAutomaticRenewalFailureLogEvent(any(), any(), any());
  }

  @Test
  void shouldNotFetchPatronBlocksWhenOnlyShortTermLoansOnPage() {
    var conditions = new AppliedRuleConditions(false, false, false);
    var patron = randomUUID();
    var loan = loan(randomUUID(), randomUUID(), randomUUID(), patron);
    var policy = renewableLoanPolicy(randomUUID(), hours(2), conditions);
    var fetcherCalls = new AtomicInteger();
    var coordinatedLoanIds = new CopyOnWriteArrayList<String>();
    var eventPublisher = mock(EventPublisher.class);
    when(eventPublisher.publishAutomaticRenewalFailureLogEvent(any(), any(), any()))
      .thenReturn(completedFuture(succeeded(null)));
    var dataSources = new BulkRenewalPageProcessor.PageDataSources(defaultDependencies(),
      ids -> completedFuture(succeeded(new MultipleRecords<>(List.of(), 0))),
      userIds -> completedFuture(succeeded(Map.of(patron.toString(), user(patron)))),
      emptyRequestQueueLookup(),
      ignoredLoan -> completedFuture(succeeded(policy)));

    var processor = new BulkRenewalPageProcessor(dataSources,
      userIds -> {
        fetcherCalls.incrementAndGet();
        return noPatronBlocks().apply(userIds);
      },
      (context, errorHandler) -> {
        coordinatedLoanIds.add(context.getLoan().getId());
        return completedFuture(succeeded(context));
      },
      OkapiPermissions.empty(), new JsonObject(), eventPublisher);

    var result = processor.processPage(
      page(loan), "trigger-user", "job-only-short-term", 1).join();

    assertTrue(result.succeeded());
    assertEquals(0, result.value().attemptedCount());
    assertEquals(0, result.value().successfulCount());
    assertEquals(0, result.value().failedCount());
    assertEquals(0, fetcherCalls.get());
    assertTrue(coordinatedLoanIds.isEmpty());
    verify(eventPublisher, never()).publishAutomaticRenewalFailureLogEvent(any(), any(), any());
  }

  private Loan renewableLoan(UUID userId) {
    return loan(randomUUID(), randomUUID(), randomUUID(), userId)
      .changeDueDate(ZonedDateTime.now().plusDays(5));
  }

  private AutomatedPatronBlocks patronBlocks(JsonObject... blocks) {
    return AutomatedPatronBlocks.from(new JsonObject()
      .put("automatedPatronBlocks", new JsonArray(List.of(blocks))));
  }

  private JsonObject patronBlock(boolean blockBorrowing, boolean blockRenewals, String message) {
    return new JsonObject()
      .put("patronBlockConditionId", randomUUID().toString())
      .put("blockBorrowing", blockBorrowing)
      .put("blockRenewals", blockRenewals)
      .put("blockRequests", false)
      .put("message", message);
  }

  private BulkRenewalPageProcessor processorForLoans(List<Loan> loans,
    Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>>
      automatedPatronBlocksFetcher, List<String> coordinatedLoanIds) {

    var conditions = new AppliedRuleConditions(false, false, false);
    var policy = renewableLoanPolicy(randomUUID(), conditions);
    var renewal = regularRenewalCoordinator(ZonedDateTime.now());
    Map<String, User> usersById = new HashMap<>();
    loans.forEach(loan -> usersById.put(loan.getUserId(), user(UUID.fromString(loan.getUserId()))));

    return pageProcessor(
      defaultDependencies(),
      itemIds -> completedFuture(succeeded(new MultipleRecords<>(List.of(), 0))),
      userIds -> completedFuture(succeeded(usersById)),
      automatedPatronBlocksFetcher,
      emptyRequestQueueLookup(),
      loan -> completedFuture(succeeded(policy)),
      (context, errorHandler) -> {
        coordinatedLoanIds.add(context.getLoan().getId());
        return renewal.apply(context, errorHandler);
      });
  }

  private Loan loan(UUID loanId, UUID itemId, UUID instanceId) {
    return loan(loanId, itemId, instanceId, null);
  }

  private Loan loan(UUID loanId, UUID itemId, UUID instanceId, UUID userId) {
    return new LoanBuilder()
      .withId(loanId)
      .withItemId(itemId)
      .withUserId(userId)
      .withDueDate(ZonedDateTime.now().plusDays(1))
      .asDomainObject()
      .withItem(item(itemId, instanceId));
  }

  private Loan loanWithoutItem(UUID loanId, UUID itemId, UUID userId) {
    return new LoanBuilder()
      .withId(loanId)
      .withItemId(itemId)
      .withUserId(userId)
      .withDueDate(ZonedDateTime.now().plusDays(1))
      .asDomainObject();
  }

  private Item item(UUID itemId, UUID instanceId) {
    var item = mock(Item.class);

    when(item.isFound()).thenReturn(true);
    when(item.getItemId()).thenReturn(itemId.toString());
    when(item.getInstanceId()).thenReturn(instanceId.toString());
    when(item.getStatus()).thenReturn(ItemStatus.CHECKED_OUT);
    when(item.getStatusName()).thenReturn("Checked out");

    return item;
  }

  private User user(UUID userId) {
    return User.from(new UserBuilder().withId(userId.toString()).create());
  }

  private Request itemLevelRequest(UUID requestId, UUID itemId, UUID instanceId, int position) {
    return itemLevelRequest(requestId, itemId, instanceId, position,
      RequestBuilder.OPEN_NOT_YET_FILLED);
  }

  private Request itemLevelRequest(UUID requestId, UUID itemId, UUID instanceId, int position,
    String status) {

    return new RequestBuilder()
      .withId(requestId)
      .withItemId(itemId)
      .withInstanceId(instanceId)
      .withPosition(position)
      .withStatus(status)
      .itemRequestLevel()
      .hold()
      .asDomainObject();
  }

  private Request titleLevelRequest(UUID requestId, UUID instanceId, int position) {
    return new RequestBuilder()
      .withId(requestId)
      .withNoItemId()
      .withInstanceId(instanceId)
      .withPosition(position)
      .withStatus(RequestBuilder.OPEN_NOT_YET_FILLED)
      .titleRequestLevel()
      .hold()
      .asDomainObject();
  }

  private List<Integer> queuePositions(RequestQueue requestQueue) {
    return requestQueue.getRequests().stream()
      .map(Request::getPosition)
      .toList();
  }

  private List<RequestStatus> queueStatuses(RequestQueue requestQueue) {
    return requestQueue.getRequests().stream()
      .map(Request::getStatus)
      .toList();
  }

  private LoanPolicy loanPolicy(UUID policyId, AppliedRuleConditions ruleConditions) {
    return new LoanPolicy(new LoanPolicyBuilder()
      .withId(policyId)
      .withAutomaticRenewal(true)
      .withFirstAutomaticRenewalAttemptDaysBeforeDueDate(365)
      .create(),
      new NoFixedDueDateSchedules(), new NoFixedDueDateSchedules(), ruleConditions);
  }

  private LoanPolicy renewableLoanPolicy(UUID policyId, AppliedRuleConditions ruleConditions) {
    return renewableLoanPolicy(policyId, days(10), ruleConditions);
  }

  private LoanPolicy renewableLoanPolicy(UUID policyId, Period loanPeriod,
    AppliedRuleConditions ruleConditions) {

    return new LoanPolicy(new LoanPolicyBuilder()
      .withId(policyId)
      .rolling(loanPeriod)
      .renewFromCurrentDueDate()
      .withAutomaticRenewal(true)
      .withFirstAutomaticRenewalAttemptDaysBeforeDueDate(365)
      .create(), new NoFixedDueDateSchedules(), new NoFixedDueDateSchedules(),
      ruleConditions);
  }

  private LoanPolicy nonRenewableLoanPolicy(UUID policyId,
    AppliedRuleConditions ruleConditions) {

    // Build the JSON manually so that automaticRenewal=true is preserved even when
    // renewable=false (LoanPolicyBuilder skips the renewalsPolicy block when not renewable).
    var policyJson = new LoanPolicyBuilder()
      .withId(policyId)
      .rolling(days(10))
      .renewFromCurrentDueDate()
      .notRenewable()
      .create();
    var renewalsPolicy = new JsonObject()
      .put("automaticRenewal", true)
      .put("firstAutomaticRenewalAttemptDaysBeforeDueDate", 365);
    policyJson.put("renewalsPolicy", renewalsPolicy);
    return new LoanPolicy(policyJson,
      new NoFixedDueDateSchedules(), new NoFixedDueDateSchedules(),
      ruleConditions);
  }

  private MultipleRecords<Loan> page(Loan... loans) {
    return new MultipleRecords<>(List.of(loans), loans.length);
  }

  @Test
  void stopsBeforeNextLoanButCompletesTheDispatchedRenewal() {
    var control = mock(BulkRenewalJobControl.class);
    when(control.addEligible(2)).thenReturn(Result.emptyAsync());
    when(control.canDispatch()).thenReturn(Result.ofAsync(true), Result.ofAsync(false));
    when(control.recordRenewal(true)).thenReturn(Result.emptyAsync());
    var inFlight = new CompletableFuture<Result<RenewalContext>>();
    var stored = new AtomicInteger();
    var dispatched = new AtomicInteger();
    var processor = controlledProcessor(control, (context, errorHandler) -> {
      dispatched.incrementAndGet();
      return inFlight.thenApply(ignored -> succeeded(context));
    }, page -> {
      stored.incrementAndGet();
      return Result.emptyAsync();
    });
    var result = processor.processPage(controlledLoans(), "user", "job", 1);
    assertEquals(1, dispatched.get());
    assertTrue(!result.isDone());
    inFlight.complete(succeeded(null));
    assertTrue(result.join().succeeded());
    assertEquals(1, dispatched.get());
    assertEquals(1, stored.get());
    verify(control).recordRenewal(true);
  }

  @Test
  void failedProgressWritePreventsNextLoanDispatch() {
    var control = mock(BulkRenewalJobControl.class);
    when(control.addEligible(2)).thenReturn(Result.emptyAsync());
    when(control.canDispatch()).thenReturn(Result.ofAsync(true));
    when(control.recordRenewal(true)).thenReturn(completedFuture(failedDueToServerError("job write failed")));
    var dispatched = new AtomicInteger();
    var processor = controlledProcessor(control, (context, errorHandler) -> {
      dispatched.incrementAndGet();
      return Result.ofAsync(context);
    }, page -> Result.emptyAsync());
    assertTrue(processor.processPage(controlledLoans(), "user", "job", 1).join().failed());
    assertEquals(1, dispatched.get());
  }

  private MultipleRecords<Loan> controlledLoans() {
    return page(loan(randomUUID(), randomUUID(), randomUUID(), randomUUID()),
      loan(randomUUID(), randomUUID(), randomUUID(), randomUUID()));
  }

  private BulkRenewalPageProcessor controlledProcessor(BulkRenewalJobControl control,
    BiFunction<RenewalContext, CirculationErrorHandler,
      CompletableFuture<Result<RenewalContext>>> renewal,
    BulkRenewOpenLoansService.PageCompletionHandler completion) {

    var dataSources = new BulkRenewalPageProcessor.PageDataSources(defaultDependencies(),
      ids -> Result.ofAsync(new MultipleRecords<>(ids.stream()
        .map(id -> item(UUID.fromString(id), randomUUID())).toList(), ids.size())),
      ids -> Result.ofAsync(ids.stream().collect(Collectors.toMap(Function.identity(),
        id -> user(UUID.fromString(id))))), emptyRequestQueueLookup(),
      loan -> Result.ofAsync(renewableLoanPolicy(randomUUID(),
        new AppliedRuleConditions(false, false, false))));
    return new BulkRenewalPageProcessor(dataSources, noPatronBlocks(), renewal,
      OkapiPermissions.empty(), new JsonObject(), noOpEventPublisher(), control, completion);
  }

  private BulkRenewalCachedDependencies defaultDependencies() {
    return new BulkRenewalCachedDependencies(
      () -> completedFuture(succeeded(TlrSettingsConfiguration.defaultSettings())),
      () -> completedFuture(succeeded(ZoneId.of("UTC"))));
  }

  private BulkRenewalRequestQueueLookup emptyRequestQueueLookup() {
    return new BulkRenewalRequestQueueLookup(
      itemIds -> completedFuture(succeeded(List.of())),
      instanceIds -> completedFuture(succeeded(List.of())));
  }

  private BulkRenewalPageProcessor pageProcessor(
    BulkRenewalCachedDependencies dependencies,
    Function<Collection<String>, CompletableFuture<Result<MultipleRecords<Item>>>> itemFetcher,
    Function<Collection<String>, CompletableFuture<Result<Map<String, User>>>> userFetcher,
    BulkRenewalRequestQueueLookup requestQueueLookup,
    Function<Loan, CompletableFuture<Result<LoanPolicy>>> loanPolicyResolver,
    BiFunction<RenewalContext, CirculationErrorHandler,
      CompletableFuture<Result<RenewalContext>>> renewalCoordinator) {

    var dataSources = new BulkRenewalPageProcessor.PageDataSources(dependencies, itemFetcher,
      userFetcher, requestQueueLookup, loanPolicyResolver);
    return pageProcessor(dataSources, noPatronBlocks(), renewalCoordinator);
  }

  private BulkRenewalPageProcessor pageProcessor(
    BulkRenewalCachedDependencies dependencies,
    Function<Collection<String>, CompletableFuture<Result<MultipleRecords<Item>>>> itemFetcher,
    Function<Collection<String>, CompletableFuture<Result<Map<String, User>>>> userFetcher,
    Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>>
      automatedPatronBlocksFetcher,
    BulkRenewalRequestQueueLookup requestQueueLookup,
    Function<Loan, CompletableFuture<Result<LoanPolicy>>> loanPolicyResolver,
    BiFunction<RenewalContext, CirculationErrorHandler,
      CompletableFuture<Result<RenewalContext>>> renewalCoordinator) {

    var dataSources = new BulkRenewalPageProcessor.PageDataSources(dependencies, itemFetcher,
      userFetcher, requestQueueLookup, loanPolicyResolver);
    return pageProcessor(dataSources, automatedPatronBlocksFetcher, renewalCoordinator);
  }

  private BulkRenewalPageProcessor pageProcessor(
    BulkRenewalPageProcessor.PageDataSources dataSources,
    Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>>
      automatedPatronBlocksFetcher,
    BiFunction<RenewalContext, CirculationErrorHandler,
      CompletableFuture<Result<RenewalContext>>> renewalCoordinator) {

    return new BulkRenewalPageProcessor(dataSources, automatedPatronBlocksFetcher, renewalCoordinator,
      OkapiPermissions.empty(), new JsonObject(), noOpEventPublisher());
  }

  private Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>>
    noPatronBlocks() {

    return userIds -> completedFuture(userIds.stream().collect(Collectors.toMap(
      Function.identity(), userId -> succeeded(new AutomatedPatronBlocks()))));
  }

  private static EventPublisher noOpEventPublisher() {
    var publisher = mock(EventPublisher.class);
    when(publisher.publishAutomaticRenewalFailureLogEvent(any(), any(), any()))
      .thenReturn(completedFuture(succeeded(null)));
    return publisher;
  }

  private BiFunction<RenewalContext, CirculationErrorHandler,
    CompletableFuture<Result<RenewalContext>>> noOpRenewalCoordinator() {

    return (context, errorHandler) -> completedFuture(succeeded(context));
  }

  private BiFunction<RenewalContext, CirculationErrorHandler,
    CompletableFuture<Result<RenewalContext>>> regularRenewalCoordinator(
      ZonedDateTime renewDate) {

    var resource = new RenewByBarcodeResource(null);

    return (context, errorHandler) -> completedFuture(
      resource.regularRenew(context, errorHandler, renewDate));
  }
}
