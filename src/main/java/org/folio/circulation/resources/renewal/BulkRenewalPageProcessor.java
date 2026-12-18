package org.folio.circulation.resources.renewal;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toMap;
import static org.folio.circulation.resources.handlers.error.CirculationErrorType.USER_IS_BLOCKED_AUTOMATICALLY;
import static org.folio.circulation.resources.handlers.error.CirculationErrorType.USER_IS_INACTIVE;
import static org.folio.circulation.support.results.CommonFailures.failedDueToServerError;
import static org.folio.circulation.support.results.Result.succeeded;

import java.lang.invoke.MethodHandles;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.circulation.domain.AutomatedPatronBlock;
import org.folio.circulation.domain.AutomatedPatronBlocks;
import org.folio.circulation.domain.Item;
import org.folio.circulation.domain.Loan;
import org.folio.circulation.domain.MultipleRecords;
import org.folio.circulation.domain.RequestQueue;
import org.folio.circulation.domain.User;
import org.folio.circulation.domain.configuration.TlrSettingsConfiguration;
import org.folio.circulation.domain.policy.LoanPolicy;
import org.folio.circulation.domain.validation.AutomatedPatronBlocksValidator;
import org.folio.circulation.resources.context.RenewalContext;
import org.folio.circulation.resources.handlers.error.CirculationErrorHandler;
import org.folio.circulation.resources.handlers.error.OverridingErrorHandler;
import org.folio.circulation.services.EventPublisher;
import org.folio.circulation.support.HttpFailure;
import org.folio.circulation.support.ValidationErrorFailure;
import org.folio.circulation.support.http.OkapiPermissions;
import org.folio.circulation.support.results.CommonFailures;
import org.folio.circulation.support.results.Result;

import io.vertx.core.json.JsonObject;

public class BulkRenewalPageProcessor {
  private static final Logger log = LogManager.getLogger(MethodHandles.lookup().lookupClass());
  private static final int DEFAULT_ID_CHUNK_SIZE = BulkRenewalChunkedFetchSupport.ITEM_ID_CHUNK_SIZE;

  private final PageDataSources dataSources;
  private final Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>>
    automatedPatronBlocksFetcher;
  private final BiFunction<RenewalContext, CirculationErrorHandler,
    CompletableFuture<Result<RenewalContext>>> renewalCoordinator;
  private final OkapiPermissions okapiPermissions;
  private final JsonObject renewalRequest;
  private final EventPublisher eventPublisher;
  private final BulkRenewalJobControl control;
  private final BulkRenewOpenLoansService.PageCompletionHandler completion;

  BulkRenewalPageProcessor(PageDataSources dataSources,
    Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>> automatedPatronBlocksFetcher,
    BiFunction<RenewalContext, CirculationErrorHandler,
      CompletableFuture<Result<RenewalContext>>> renewalCoordinator,
    OkapiPermissions okapiPermissions,
    JsonObject renewalRequest,
    EventPublisher eventPublisher) {

    this(dataSources, automatedPatronBlocksFetcher, renewalCoordinator, okapiPermissions, renewalRequest, eventPublisher,
      null, null);
  }

  BulkRenewalPageProcessor(PageDataSources dataSources,
    Function<Collection<String>, CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>>> automatedPatronBlocksFetcher,
    BiFunction<RenewalContext, CirculationErrorHandler,
      CompletableFuture<Result<RenewalContext>>> renewalCoordinator,
    OkapiPermissions okapiPermissions, JsonObject renewalRequest, EventPublisher eventPublisher,
    BulkRenewalJobControl control, BulkRenewOpenLoansService.PageCompletionHandler completion) {

    this.dataSources = dataSources;
    this.automatedPatronBlocksFetcher = automatedPatronBlocksFetcher;
    this.renewalCoordinator = renewalCoordinator;
    this.okapiPermissions = okapiPermissions == null ? OkapiPermissions.empty() : okapiPermissions;
    this.renewalRequest = renewalRequest == null ? new JsonObject() : renewalRequest.copy();
    this.eventPublisher = eventPublisher;
    this.control = control;
    this.completion = completion;
  }

  public CompletableFuture<Result<BulkRenewalPageContext>> processPage(
    MultipleRecords<Loan> records, String triggeringUserId, String jobId, int pageNumber) {

    final List<Loan> pageLoans = records == null
      ? List.of()
      : records.getRecords().stream()
        .filter(Objects::nonNull)
        .toList();

    if (pageLoans.isEmpty()) {
      return completedFuture(succeeded(new BulkRenewalPageContext(
        List.of(), Map.of(), null, triggeringUserId,
        List.of(), Map.of())));
    }

    return enrichPage(pageLoans)
      .thenCompose(result -> result.after(preparedPage ->
        filterEligibleLoans(preparedPage, triggeringUserId)
          .thenCompose(filterResult -> filterResult.after(filteredPage ->
            renewPage(filteredPage, triggeringUserId, jobId, pageNumber)))));
  }

  private CompletableFuture<Result<PreparedPage>> enrichPage(Collection<Loan> loans) {
    return dataSources.cachedDependencies().getTlrSettings()
      .thenCompose(tlrSettingsResult -> dataSources.cachedDependencies().getTimeZone()
        .thenCompose(timeZoneResult -> fetchItems(loans)
          .thenCompose(itemsResult -> fetchUsers(loans)
            .thenCompose(usersResult -> buildPreparedPage(loans, tlrSettingsResult,
              timeZoneResult, itemsResult, usersResult)))));
  }

  private CompletableFuture<Result<PreparedPage>> buildPreparedPage(Collection<Loan> loans,
    Result<TlrSettingsConfiguration> tlrSettingsResult, Result<ZoneId> timeZoneResult,
    Result<MultipleRecords<Item>> itemsResult, Result<Map<String, User>> usersResult) {

    return tlrSettingsResult.after(tlrSettings -> timeZoneResult.after(timeZone ->
      itemsResult.after(items -> usersResult.after(users -> {
        List<Loan> enrichedLoans = enrichLoans(loans, items, users);

        List<Loan> validLoans = new ArrayList<>();
        for (Loan loan : enrichedLoans) {
          if (loan.getItem() == null || loan.getItem().isNotFound()) {
            log.warn("buildPreparedPage:: loanId={} itemId={} has no item data, skipping loan from bulk renewal",
              loan.getId(), loan.getItemId());
          } else {
            validLoans.add(loan);
          }
        }

        return dataSources.requestQueueLookup().lookupByLoanId(validLoans, tlrSettings)
          .thenApply(requestQueuesResult -> requestQueuesResult.map(requestQueues ->
            new PreparedPage(validLoans, requestQueues, tlrSettings, timeZone)));
      }))));
  }

  private CompletableFuture<Result<FilteredPage>> filterEligibleLoans(
    PreparedPage preparedPage, String triggeringUserId) {

    List<Loan> loans = preparedPage.loans();
    Map<String, LoanPolicy> policiesByLoanId = new LinkedHashMap<>();

    // Resolve policies sequentially (failed lookups are skipped — the loan will be treated as
    // having no policy and silently excluded by the filter)
    CompletableFuture<Void> policyResolution = completedFuture(null);
    for (Loan loan : loans) {
      policyResolution = policyResolution.thenCompose(ignored ->
        dataSources.loanPolicyResolver().apply(loan).thenAccept(result -> {
          if (result.succeeded()) {
            policiesByLoanId.put(loan.getId(), result.value());
          } else {
            log.warn("filterEligibleLoans:: loanId={} policy lookup failed, excluding from batch",
              loan.getId());
          }
        }));
    }

    return policyResolution.thenCompose(ignored -> {
      AutomaticRenewalEligibilityResult eligibility = BulkRenewalEligibilityFilter.filter(
        loans, policiesByLoanId, preparedPage.requestQueuesByLoanId(), preparedPage.timeZone());

      // Publish Circulation log entries for hold/recall exclusions
      List<CompletableFuture<Void>> logEvents = new ArrayList<>();
      for (Map.Entry<String, HttpFailure> entry : eligibility.holdRecallFailures().entrySet()) {
        var loanId = entry.getKey();
        var reason = entry.getValue() instanceof ValidationErrorFailure vef
          ? vef.getErrors().stream().map(e -> e.getMessage()).collect(joining("; "))
          : entry.getValue().toString();
        loans.stream()
          .filter(l -> l.getId().equals(loanId))
          .findFirst()
          .ifPresent(loan -> logEvents.add(
            eventPublisher.publishAutomaticRenewalFailureLogEvent(loan, reason, triggeringUserId)
              .thenApply(r -> null)));
      }

      return CompletableFuture.allOf(logEvents.toArray(CompletableFuture[]::new))
        .thenApply(v -> succeeded(new FilteredPage(
          eligibility.eligible(),
          eligibility.holdRecallFailures(),
          preparedPage.requestQueuesByLoanId(),
          preparedPage.timeZone(),
          preparedPage.tlrSettings(),
          policiesByLoanId)));
    });
  }

  private CompletableFuture<Result<BulkRenewalPageContext>> renewPage(
    FilteredPage filteredPage, String triggeringUserId, String jobId, int pageNumber) {

    return fetchAutomatedPatronBlocks(filteredPage.loans())
      .thenCompose(blocksByUserId -> renewPage(filteredPage, blocksByUserId, triggeringUserId));
  }

  private CompletableFuture<Result<BulkRenewalPageContext>> renewPage(
    FilteredPage filteredPage, Map<String, Result<AutomatedPatronBlocks>> blocksByUserId,
    String triggeringUserId) {

    if (control != null) {
      return renewControlledPage(filteredPage, blocksByUserId, triggeringUserId);
    }

    final List<RenewalContext> successfulRenewalContexts = new ArrayList<>();
    // Pre-populate with hold/recall failures recorded during eligibility filtering
    final Map<String, HttpFailure> failedRenewalsByLoanId =
      new LinkedHashMap<>(filteredPage.holdRecallFailures());

    CompletableFuture<Void> processing = completedFuture(null);

    for (Loan loan : filteredPage.loans()) {
      processing = processing.thenCompose(unused -> renewLoan(filteredPage, loan, triggeringUserId, blocksByUserId)
        .handle((result, error) -> {
          if (error != null) {
            failedRenewalsByLoanId.put(loan.getId(), failedDueToServerError(error).cause());
            return null;
          }

          if (result.succeeded()) {
            successfulRenewalContexts.add(result.value());
          } else {
            failedRenewalsByLoanId.put(loan.getId(), result.cause());
          }

          return null;
        }));
    }

    return processing.thenApply(unused -> succeeded(new BulkRenewalPageContext(
      filteredPage.loans(), filteredPage.requestQueuesByLoanId(), filteredPage.timeZone(),
      triggeringUserId, successfulRenewalContexts, failedRenewalsByLoanId)));
  }

  private CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>> fetchAutomatedPatronBlocks(List<Loan> loans) {
    final Set<String> userIds = loans.stream()
      .map(Loan::getUserId)
      .filter(Objects::nonNull)
      .collect(toCollection(LinkedHashSet::new));

    if (userIds.isEmpty()) {
      log.info("fetchAutomatedPatronBlocks:: no patrons to check, skipping batch lookup");
      return completedFuture(Map.of());
    }

    return automatedPatronBlocksFetcher.apply(userIds)
      .exceptionally(error -> {
        final Map<String, Result<AutomatedPatronBlocks>> failures = new LinkedHashMap<>();
        userIds.forEach(userId -> failures.put(userId, failedDueToServerError(error)));
        return failures;
      });
  }

  private CompletableFuture<Result<BulkRenewalPageContext>> renewControlledPage(
    FilteredPage page, Map<String, Result<AutomatedPatronBlocks>> blocksByUserId,
    String triggeringUserId) {

    CompletableFuture<Result<Void>> processing = control.addEligible(page.loans().size());
    for (Loan loan : page.loans()) {
      processing = processing.thenCompose(previous -> previous.after(ignored ->
        control.canDispatch().thenCompose(gate -> gate.after(allowed -> {
          if (!Boolean.TRUE.equals(allowed)) {
            return Result.emptyAsync();
          }
          return renewLoan(page, loan, triggeringUserId, blocksByUserId)
            .exceptionally(CommonFailures::failedDueToServerError)
            .thenCompose(renewed -> {
              if (renewed.failed()) {
                return control.recordRenewal(false);
              }
              BulkRenewalPageContext single = new BulkRenewalPageContext(List.of(loan),
                page.requestQueuesByLoanId(), page.timeZone(), triggeringUserId,
                List.of(renewed.value()), Map.of());
              // Finish storing and notifying this dispatched renewal even if a stop arrives.
              return completion.complete(single)
                .exceptionally(CommonFailures::failedDueToServerError)
                .thenCompose(stored -> control.recordRenewal(stored.succeeded())
                  .thenApply(saved -> saved.failed() ? saved : stored));
            });
        }))));
    }
    return processing.thenApply(result -> result.map(ignored -> new BulkRenewalPageContext(
      List.of(), Map.of(), page.timeZone(), triggeringUserId, List.of(), Map.of())));
  }

  private CompletableFuture<Result<RenewalContext>> renewLoan(FilteredPage filteredPage,
    Loan loan, String triggeringUserId,
    Map<String, Result<AutomatedPatronBlocks>> blocksByUserId) {

    final Result<AutomatedPatronBlocks> patronBlocks = patronBlocksFor(loan, blocksByUserId);

    if (patronBlocks.failed()) {
      log.warn("renewLoan:: loanId={} skipped, automated patron blocks were not evaluated",
        loan.getId());
      return completedFuture(Result.<RenewalContext>failed(patronBlocks.cause()));
    }

    CirculationErrorHandler errorHandler = new OverridingErrorHandler(okapiPermissions);
    RenewalContext renewalContext = createRenewalContext(filteredPage, loan,
      triggeringUserId);

    // Re-use the already-resolved policy from the eligibility filter phase to avoid
    // a second rules-engine call per loan.
    LoanPolicy resolvedPolicy = filteredPage.resolvedPolicies().get(loan.getId());

    return RenewalPreRenewalValidator.refuseWhenPatronIsInactive(succeeded(renewalContext),
        errorHandler, USER_IS_INACTIVE)
      .thenApply(result -> result.next(context ->
        refuseWhenRenewalIsBlockedByAutomatedPatronBlock(context, patronBlocks.value(),
          errorHandler)))
      .thenCompose(result -> renewAfterPreRenewalValidation(result, errorHandler, resolvedPolicy))
      .exceptionally(CommonFailures::failedDueToServerError);
  }

  private static Result<AutomatedPatronBlocks> patronBlocksFor(Loan loan,
    Map<String, Result<AutomatedPatronBlocks>> blocksByUserId) {

    if (loan.getUserId() == null) {
      return succeeded(new AutomatedPatronBlocks());
    }

    final Result<AutomatedPatronBlocks> patronBlocks = blocksByUserId.get(loan.getUserId());

    return patronBlocks != null
      ? patronBlocks
      : failedDueToServerError("Automated patron blocks were not evaluated for user "
        + loan.getUserId());
  }

  private static Result<RenewalContext> refuseWhenRenewalIsBlockedByAutomatedPatronBlock(
    RenewalContext context, AutomatedPatronBlocks patronBlocks,
    CirculationErrorHandler errorHandler) {

    final List<String> messages = patronBlocks.getBlocks().stream()
      .filter(AutomatedPatronBlock::isBlockRenewal)
      .map(AutomatedPatronBlock::getMessage)
      .toList();

    if (messages.isEmpty()) {
      return succeeded(context);
    }

    return errorHandler.handleValidationError(
      AutomatedPatronBlocksValidator.automaticallyBlockedFailure(messages),
      USER_IS_BLOCKED_AUTOMATICALLY, context);
  }

  private CompletableFuture<Result<RenewalContext>> renewAfterPreRenewalValidation(
    Result<RenewalContext> result, CirculationErrorHandler errorHandler,
    LoanPolicy resolvedPolicy) {

    return result.after(renewalContext -> {
      CompletableFuture<Result<LoanPolicy>> policyFuture = resolvedPolicy != null
        ? completedFuture(succeeded(resolvedPolicy))
        : dataSources.loanPolicyResolver().apply(renewalContext.getLoan());

      return policyFuture.thenCompose(policyResult -> policyResult.after(loanPolicy -> {
        RenewalContext contextWithPolicy = renewalContext.withLoan(
          renewalContext.getLoan().withLoanPolicy(loanPolicy));

        return renewalCoordinator.apply(contextWithPolicy, errorHandler)
          .thenApply(renewalResult -> finalizeRenewal(renewalResult, errorHandler));
      }));
    });
  }

  private RenewalContext createRenewalContext(FilteredPage filteredPage, Loan loan,
    String triggeringUserId) {

    return RenewalContext.create(loan.copy(), renewalRequest.copy(), triggeringUserId)
      .withRequestQueue(filteredPage.requestQueuesByLoanId()
        .getOrDefault(loan.getId(), new RequestQueue(List.of())))
      .withTimeZone(filteredPage.timeZone())
      .withTlrSettings(filteredPage.tlrSettings());
  }

  private Result<RenewalContext> finalizeRenewal(Result<RenewalContext> result,
    CirculationErrorHandler errorHandler) {

    return result.next(errorHandler::failWithValidationErrors)
      .map(RenewalPostRenewalProcessor::unsetDueDateChangedByRecallIfNoOpenRecallsInQueue);
  }

  private CompletableFuture<Result<MultipleRecords<Item>>> fetchItems(Collection<Loan> loans) {
    final List<List<String>> itemIdPartitions = partitionsOf(loans.stream()
      .map(Loan::getItemId)
      .toList());

    if (itemIdPartitions.isEmpty()) {
      log.info("fetchItems:: No Item IDs exist for the loans, skipping fetching Items");
      return completedFuture(succeeded(MultipleRecords.empty()));
    }

    CompletableFuture<Result<MultipleRecords<Item>>> fetchedItems = completedFuture(
      succeeded(MultipleRecords.empty()));

    for (List<String> partition : itemIdPartitions) {
      fetchedItems = fetchedItems.thenCompose(existing -> existing.combineAfter(
        ignored -> dataSources.itemFetcher().apply(partition),
        MultipleRecords::combine));
    }

    return fetchedItems;
  }

  private CompletableFuture<Result<Map<String, User>>> fetchUsers(Collection<Loan> loans) {
    final List<List<String>> userIdPartitions = partitionsOf(loans.stream()
      .map(Loan::getUserId)
      .toList());

    if (userIdPartitions.isEmpty()) {
      return completedFuture(succeeded(Map.of()));
    }

    CompletableFuture<Result<Map<String, User>>> fetchedUsers = completedFuture(succeeded(Map.of()));

    for (List<String> partition : userIdPartitions) {
      fetchedUsers = fetchedUsers.thenCompose(existing -> existing.combineAfter(
        ignored -> dataSources.userFetcher().apply(partition),
        BulkRenewalPageProcessor::mergeUsers));
    }

    return fetchedUsers;
  }

  private List<Loan> enrichLoans(Collection<Loan> loans, MultipleRecords<Item> items,
    Map<String, User> users) {

    final Map<String, Item> itemsById = items.getRecords().stream()
      .filter(Objects::nonNull)
      .filter(item -> item.getItemId() != null)
      .collect(toMap(Item::getItemId, Function.identity(), (first, second) -> first));

    return loans.stream()
      .map(loan -> loan
        .withItem(itemsById.getOrDefault(loan.getItemId(), loan.getItem()))
        .withUser(users.getOrDefault(loan.getUserId(), loan.getUser())))
      .toList();
  }

  private static Map<String, User> mergeUsers(Map<String, User> first,
    Map<String, User> second) {

    final Map<String, User> merged = new LinkedHashMap<>(first);
    merged.putAll(second);

    return merged;
  }

  private static List<List<String>> partitionsOf(Collection<String> ids) {
    return BulkRenewalChunkedFetchSupport.partition(ids, DEFAULT_ID_CHUNK_SIZE);
  }

  private record PreparedPage(List<Loan> loans, Map<String, RequestQueue> requestQueuesByLoanId,
    TlrSettingsConfiguration tlrSettings, ZoneId timeZone) {
  }

  record PageDataSources(BulkRenewalCachedDependencies cachedDependencies,
    Function<Collection<String>, CompletableFuture<Result<MultipleRecords<Item>>>> itemFetcher,
    Function<Collection<String>, CompletableFuture<Result<Map<String, User>>>> userFetcher,
    BulkRenewalRequestQueueLookup requestQueueLookup,
    Function<Loan, CompletableFuture<Result<LoanPolicy>>> loanPolicyResolver) {
  }

  private record FilteredPage(List<Loan> loans, Map<String, HttpFailure> holdRecallFailures,
    Map<String, RequestQueue> requestQueuesByLoanId, ZoneId timeZone,
    TlrSettingsConfiguration tlrSettings, Map<String, LoanPolicy> resolvedPolicies) {
  }
}

