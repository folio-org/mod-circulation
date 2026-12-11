package org.folio.circulation.infrastructure.storage.loans;

import static org.folio.circulation.support.CqlSortBy.sortBy;
import static org.folio.circulation.support.CqlSortClause.descending;
import static org.folio.circulation.support.http.ResponseMapping.forwardOnFailure;
import static org.folio.circulation.support.http.ResponseMapping.mapUsingJson;
import static org.folio.circulation.support.http.client.PageLimit.limit;
import static org.folio.circulation.support.results.Result.succeeded;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.folio.circulation.domain.MultipleRecords;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.http.client.CqlQuery;
import org.folio.circulation.support.http.client.ResponseInterpreter;
import org.folio.circulation.support.results.Result;

import io.vertx.core.json.JsonObject;

public class BulkRenewalJobRepository {
  private final CollectionResourceClient client;

  public BulkRenewalJobRepository(Clients clients) {
    client = clients.bulkRenewalJobStorageClient();
  }

  public CompletableFuture<Result<List<JsonObject>>> findActive() {
    return CqlQuery.exactMatchAny("status", List.of("RUNNING", "STOPPING"))
      .after(query -> client.getMany(query, limit(1)))
      .thenApply(result -> result.next(response -> MultipleRecords.from(response,
        JsonObject::copy, "bulkRenewalJobs").map(records -> List.copyOf(records.getRecords()))));
  }

  public CompletableFuture<Result<JsonObject>> findLatest() {
    return CqlQuery.match("cql.allRecords", "1")
      .map(query -> query.sortBy(sortBy(descending("startedDate"), descending("id"))))
      .after(query -> client.getMany(query, limit(1)))
      .thenApply(result -> result.next(response -> MultipleRecords.from(response,
        JsonObject::copy, "bulkRenewalJobs").map(records -> records.getRecords().stream()
          .findFirst().orElse(null))));
  }

  public CompletableFuture<Result<JsonObject>> create(JsonObject job) {
    return client.post(job).thenApply(new ResponseInterpreter<JsonObject>()
      .flatMapOn(201, mapUsingJson(JsonObject::copy))
      .on(409, succeeded(null))
      .otherwise(forwardOnFailure())::flatMap);
  }

  /** A missing successor is the next unique job ID available for reservation. */
  public CompletableFuture<Result<JsonObject>> find(String id) {
    return client.get(id).thenApply(new ResponseInterpreter<JsonObject>()
      .flatMapOn(200, mapUsingJson(JsonObject::copy))
      .on(404, succeeded(null))
      .otherwise(forwardOnFailure())::flatMap);
  }

  public CompletableFuture<Result<JsonObject>> get(String id) {
    return client.get(id).thenApply(new ResponseInterpreter<JsonObject>()
      .flatMapOn(200, mapUsingJson(JsonObject::copy))
      .otherwise(forwardOnFailure())::flatMap);
  }

  /** PUT returns no body; read back the server's new optimistic-locking version. */
  public CompletableFuture<Result<JsonObject>> update(JsonObject job) {
    return client.put(job.getString("id"), job)
      .thenApply(new ResponseInterpreter<Void>()
        .flatMapOn(204, ignored -> succeeded(null))
        .otherwise(forwardOnFailure())::flatMap)
      .thenCompose(result -> result.after(ignored -> get(job.getString("id"))));
  }
}
