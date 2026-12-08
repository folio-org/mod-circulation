package org.folio.circulation.infrastructure.storage.feesandfines;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.support.http.ResponseMapping.forwardOnFailure;
import static org.folio.circulation.support.results.Result.succeeded;

import java.lang.invoke.MethodHandles;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.http.client.Response;
import org.folio.circulation.support.http.client.ResponseInterpreter;
import org.folio.circulation.support.results.Result;

import io.vertx.core.json.JsonObject;

public class ManualBlockRepository {
  private static final Logger log = LogManager.getLogger(MethodHandles.lookup().lookupClass());

  private static final ResponseInterpreter<Void> CREATED = new ResponseInterpreter<Void>()
    .on(201, succeeded(null))
    .otherwise(forwardOnFailure());

  private final CollectionResourceClient manualBlocksClient;

  public ManualBlockRepository(Clients clients) {
    manualBlocksClient = clients.userManualBlocksStorageClient();
  }

  public CompletableFuture<Result<Void>> createIfAbsent(JsonObject block) {
    return manualBlocksClient.post(block)
      .thenCompose(r -> r.after(response -> response.getStatusCode() == 400
        ? alreadyExists(block, response)
        : completedFuture(CREATED.apply(response))));
  }

  // mod-feesfines answers a POST with an existing id with a generic 400
  private CompletableFuture<Result<Void>> alreadyExists(JsonObject block, Response postResponse) {
    final String id = block.getString("id");

    return manualBlocksClient.get(id)
      .thenApply(r -> {
        if (r.succeeded() && r.value().getStatusCode() == 200) {
          log.info("createIfAbsent:: manual block {} already exists", id);
          return succeeded(null);
        }
        return CREATED.apply(postResponse);
      });
  }
}
