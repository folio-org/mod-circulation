package org.folio.circulation.infrastructure.storage.loans;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.support.results.Result.succeeded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.folio.circulation.infrastructure.storage.SettingsRepository;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.http.client.CqlQuery;
import org.folio.circulation.support.http.client.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

class BulkRenewalJobRepositoryTest {
  private Clients clients;
  private CollectionResourceClient storage;
  private BulkRenewalJobRepository repository;

  @BeforeEach
  void setup() {
    clients = mock(Clients.class);
    storage = mock(CollectionResourceClient.class);
    when(clients.bulkRenewalJobStorageClient()).thenReturn(storage);
    repository = new BulkRenewalJobRepository(clients);
  }

  @Test
  void queriesBothActiveStatusesWithASingleResultLimit() {
    when(storage.getMany(any(), any())).thenReturn(completedFuture(succeeded(new Response(200,
      new JsonObject().put("bulkRenewalJobs", new JsonArray()).put("totalRecords", 0).encode(),
      "application/json"))));
    assertTrue(repository.findActive().join().value().isEmpty());
    var activeQuery = CqlQuery.exactMatchAny("status", List.of("RUNNING", "STOPPING")).value();
    verify(storage).getMany(eq(activeQuery), argThat(limit -> limit.getLimit() == 1));
  }

  @Test
  void createConflictMeansAnotherInstanceWon() {
    when(storage.post(any())).thenReturn(completedFuture(succeeded(new Response(409, "conflict", "text/plain"))));
    var result = repository.create(new JsonObject()).join();
    assertTrue(result.succeeded());
    assertNull(result.value());
  }

  @Test
  void updatesUsingExistingVersionAndReadsNewVersion() {
    JsonObject job = new JsonObject().put("id", "job").put("status", "COMPLETED").put("_version", 7);
    when(storage.put("job", job)).thenReturn(completedFuture(succeeded(new Response(204, "", ""))));
    when(storage.get("job")).thenReturn(completedFuture(succeeded(new Response(200,
      job.copy().put("_version", 8).encode(), "application/json"))));
    assertEquals(8, repository.update(job).join().value().getInteger("_version"));
    verify(storage).put("job", job);
    assertEquals(7, job.getInteger("_version"));
  }

  @ParameterizedTest
  @ValueSource(ints = {409, 500})
  void updateFailureIsNotIgnored(int status) {
    when(storage.put(eq("job"), any())).thenReturn(completedFuture(succeeded(new Response(status, "failed", "text/plain"))));
    assertTrue(repository.update(new JsonObject().put("id", "job")).join().failed());
    verify(storage, never()).get(anyString());
  }

  @Test
  void unavailableCollectionsDoNotLookLikeEmptyStorage() {
    when(storage.getMany(any(), any())).thenReturn(completedFuture(succeeded(new Response(500, "failed", "text/plain"))));
    assertTrue(repository.findActive().join().failed());
    assertTrue(repository.findLatest().join().failed());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "invalid/timezone", "missing"})
  void requiredTimezoneRejectsMissingOrInvalidConfiguration(String timezone) {
    when(clients.localeClient()).thenReturn(storage);
    JsonObject locale = new JsonObject();
    if (!"missing".equals(timezone)) {
      locale.put("timezone", timezone);
    }
    when(storage.get()).thenReturn(completedFuture(succeeded(new Response(200, locale.encode(), "application/json"))));
    assertTrue(new SettingsRepository(clients).lookupRequiredTimeZone().join().failed());
  }

  @Test
  void requiredTimezoneDoesNotFallbackWhenLocaleIsUnavailable() {
    when(clients.localeClient()).thenReturn(storage);
    when(storage.get()).thenReturn(completedFuture(succeeded(new Response(500, "failed", "text/plain"))));
    assertTrue(new SettingsRepository(clients).lookupRequiredTimeZone().join().failed());
  }
}
