package org.folio.circulation.infrastructure.storage;

import static java.util.Objects.isNull;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.support.results.CommonFailures.failedDueToServerError;
import static org.folio.circulation.support.results.Result.ofAsync;
import static org.folio.circulation.support.results.Result.succeeded;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.circulation.domain.AutomatedPatronBlocks;
import org.folio.circulation.resources.renewal.BulkRenewalChunkedFetchSupport;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.FetchSingleRecord;
import org.folio.circulation.support.HttpFailure;
import org.folio.circulation.support.ServerErrorFailure;
import org.folio.circulation.support.http.client.Response;
import org.folio.circulation.support.results.Result;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

public class AutomatedPatronBlocksRepository {
  private static final Logger log = LogManager.getLogger(MethodHandles.lookup().lookupClass());
  private static final int BATCH_REQUEST_USER_ID_LIMIT = 1000;
  private static final String STATUS_SUCCESS = "SUCCESS";
  private static final String STATUS_ERROR = "ERROR";

  private final CollectionResourceClient automatedPatronBlocksClient;
  private final CollectionResourceClient automatedPatronBlocksBatchClient;

  public AutomatedPatronBlocksRepository(Clients clients) {
    automatedPatronBlocksClient = clients.automatedPatronBlocksClient();
    automatedPatronBlocksBatchClient = clients.automatedPatronBlocksBatchClient();
  }

  public CompletableFuture<Result<AutomatedPatronBlocks>> findByUserId(String userId) {
    if(isNull(userId)) {
      return ofAsync(() -> null);
    }

    return FetchSingleRecord.<AutomatedPatronBlocks>forRecord("automatedPatronBlocks")
      .using(automatedPatronBlocksClient)
      .mapTo(AutomatedPatronBlocks::from)
      .whenNotFound(succeeded(new AutomatedPatronBlocks()))
      .fetch(userId);
  }

  /**
   * Looks up automated patron blocks for many patrons using the batch API.
   * User IDs are deduplicated and sent in requests of at most 1,000 IDs. Every distinct
   * requested ID gets an entry in the returned map; a failed {@link Result} means the
   * patron could not be evaluated (the caller must not treat that as "no blocks").
   * The returned future never completes exceptionally and no fallback to the
   * single-patron endpoint is performed.
   */
  public CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>> findByUserIds(
    Collection<String> userIds) {

    if (userIds == null) {
      return completedFuture(Map.of());
    }

    List<List<String>> chunks = BulkRenewalChunkedFetchSupport.partition(
      new LinkedHashSet<>(userIds), BATCH_REQUEST_USER_ID_LIMIT);

    CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>> combined =
      completedFuture(new LinkedHashMap<>());

    for (List<String> chunk : chunks) {
      combined = combined.thenCompose(accumulated -> findChunk(chunk)
        .thenApply(chunkResults -> {
          accumulated.putAll(chunkResults);
          return accumulated;
        }));
    }

    return combined;
  }

  private CompletableFuture<Map<String, Result<AutomatedPatronBlocks>>> findChunk(
    List<String> userIds) {

    JsonObject request = new JsonObject().put("userIds", new JsonArray(userIds));
    log.info("findChunk:: requesting automated patron blocks for {} patrons", userIds.size());

    // starting from a completed future turns a synchronous failure of post() into a
    // failed future, so it is handled like any other request-level failure
    return completedFuture(null)
      .thenCompose(ignored -> automatedPatronBlocksBatchClient.post(request))
      .handle((result, error) -> {
        if (error != null) {
          return failAll(userIds, new ServerErrorFailure(error));
        }
        if (result.failed()) {
          return failAll(userIds, result.cause());
        }
        return interpret(userIds, result.value());
      });
  }

  private static Map<String, Result<AutomatedPatronBlocks>> interpret(List<String> userIds,
    Response response) {

    if (response.getStatusCode() != 200) {
      return failAll(userIds, new ServerErrorFailure(
        "Batch automated patron blocks request failed with status "
          + response.getStatusCode()));
    }

    final Map<String, List<JsonObject>> resultsByUserId;

    try {
      resultsByUserId = groupByUserId(response.getJson());
    } catch (RuntimeException e) {
      return failAll(userIds, new ServerErrorFailure(
        "Unreadable batch automated patron blocks response: " + e.getMessage()));
    }

    Map<String, Result<AutomatedPatronBlocks>> interpreted = new LinkedHashMap<>();

    for (String userId : userIds) {
      interpreted.put(userId,
        interpretPatronResult(userId, resultsByUserId.getOrDefault(userId, List.of())));
    }

    return interpreted;
  }

  private static Map<String, List<JsonObject>> groupByUserId(JsonObject body) {
    Map<String, List<JsonObject>> grouped = new HashMap<>();

    for (Object entry : body.getJsonArray("results", new JsonArray())) {
      if (entry instanceof JsonObject result && result.getString("userId") != null) {
        grouped.computeIfAbsent(result.getString("userId"), key -> new ArrayList<>())
          .add(result);
      }
    }

    return grouped;
  }

  private static Result<AutomatedPatronBlocks> interpretPatronResult(String userId,
    List<JsonObject> results) {

    if (results.isEmpty()) {
      return evaluationFailed(userId, "no result was returned");
    }
    if (results.size() > 1) {
      return evaluationFailed(userId, "multiple results were returned");
    }

    JsonObject result = results.get(0);

    try {
      String status = result.getString("status");

      if (STATUS_SUCCESS.equals(status)) {
        JsonArray blocks = result.getJsonArray("automatedPatronBlocks");

        if (blocks == null) {
          return evaluationFailed(userId, "SUCCESS result has no automatedPatronBlocks");
        }

        String invalidBlock = findInvalidBlock(blocks);

        if (invalidBlock != null) {
          return evaluationFailed(userId, invalidBlock);
        }

        return succeeded(AutomatedPatronBlocks.from(result));
      }

      if (STATUS_ERROR.equals(status)) {
        JsonObject error = result.getJsonObject("error");
        return evaluationFailed(userId, error == null
          ? "ERROR result has no error"
          : "evaluation failed: " + error.getString("message"));
      }

      return evaluationFailed(userId, "unsupported status " + status);
    } catch (RuntimeException e) {
      return evaluationFailed(userId, "malformed result: " + e.getMessage());
    }
  }

  /**
   * Bulk renewal depends on blockRenewals and message only, both required by the
   * mod-patron-blocks schema. A block missing them must not be read as "does not block".
   */
  private static String findInvalidBlock(JsonArray blocks) {
    for (int i = 0; i < blocks.size(); i++) {
      if (!(blocks.getValue(i) instanceof JsonObject block)) {
        return "automatedPatronBlocks[" + i + "] is not an object";
      }
      if (!(block.getValue("blockRenewals") instanceof Boolean)) {
        return "automatedPatronBlocks[" + i + "] has no valid blockRenewals";
      }
      if (!(block.getValue("message") instanceof String)) {
        return "automatedPatronBlocks[" + i + "] has no valid message";
      }
    }

    return null;
  }

  private static Result<AutomatedPatronBlocks> evaluationFailed(String userId, String reason) {
    log.warn("evaluationFailed:: userId={} reason={}", userId, reason);

    return failedDueToServerError(
      "Automated patron blocks could not be evaluated for user " + userId + ": " + reason);
  }

  private static Map<String, Result<AutomatedPatronBlocks>> failAll(Collection<String> userIds,
    HttpFailure failure) {

    log.warn("failAll:: batch request failed, {} patrons could not be evaluated: {}",
      userIds.size(), failure);

    Map<String, Result<AutomatedPatronBlocks>> failures = new LinkedHashMap<>();
    userIds.forEach(userId -> failures.put(userId, Result.failed(failure)));

    return failures;
  }
}
