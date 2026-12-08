package org.folio.circulation.infrastructure.storage.feesandfines;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.support.http.ResponseMapping.forwardOnFailure;
import static org.folio.circulation.support.results.Result.succeeded;

import java.lang.invoke.MethodHandles;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.folio.circulation.domain.ManualBlock;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.http.client.Response;
import org.folio.circulation.support.http.client.ResponseInterpreter;
import org.folio.circulation.support.results.CommonFailures;
import org.folio.circulation.support.results.Result;

/**
 * Creates manual patron blocks in mod-feesfines. mod-feesfines answers a POST with an id that
 * already exists with a generic 400, so after a 400 a GET checks whether the block exists.
 */
public class ManualBlockRepository {
  private static final Logger log = LogManager.getLogger(MethodHandles.lookup().lookupClass());

  private static final ResponseInterpreter<Void> CREATED = new ResponseInterpreter<Void>()
    .on(201, succeeded(null))
    .otherwise(forwardOnFailure());

  private static final ResponseInterpreter<Boolean> EXISTS = new ResponseInterpreter<Boolean>()
    .on(200, succeeded(true))
    .on(404, succeeded(false))
    .otherwise(forwardOnFailure());

  private final CollectionResourceClient manualBlocksClient;

  public ManualBlockRepository(Clients clients) {
    manualBlocksClient = clients.userManualBlocksStorageClient();
  }

  /**
   * Creates the block unless a block with its id already exists. Any failure, including an
   * exception, is returned as a failed result.
   */
  public CompletableFuture<Result<Void>> createIfAbsent(ManualBlock block) {
    return manualBlocksClient.post(block.toJson())
      .thenCompose(r -> r.after(response -> response.getStatusCode() == 400
        ? alreadyExists(block, response)
        : completedFuture(CREATED.apply(response))))
      .exceptionally(CommonFailures::failedDueToServerError);
  }

  /**
   * A 400 can mean that the block already exists (created by an earlier or concurrent run).
   * Unless the block is found, the original 400 is the failure, also when the check fails.
   */
  private CompletableFuture<Result<Void>> alreadyExists(ManualBlock block,
    Response postResponse) {

    return manualBlocksClient.get(block.getId())
      .thenApply(EXISTS::flatMap)
      .thenApply(r -> {
        if (r.succeeded() && Boolean.TRUE.equals(r.value())) {
          log.info("createIfAbsent:: manual block {} already exists", block.getId());
          return succeeded(null);
        }
        return CREATED.apply(postResponse);
      });
  }
}
