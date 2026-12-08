package org.folio.circulation.infrastructure.storage.feesandfines;

import static org.folio.circulation.support.results.Result.failed;

import java.util.concurrent.CompletableFuture;

import org.folio.circulation.domain.ManualBlockTemplate;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.FetchSingleRecord;
import org.folio.circulation.support.RecordNotFoundFailure;
import org.folio.circulation.support.results.CommonFailures;
import org.folio.circulation.support.results.Result;

public class ManualBlockTemplateRepository {
  private static final String RECORD_TYPE = "manual block template";

  private final CollectionResourceClient manualBlockTemplatesClient;

  public ManualBlockTemplateRepository(Clients clients) {
    manualBlockTemplatesClient = clients.manualBlockTemplatesClient();
  }

  public CompletableFuture<Result<ManualBlockTemplate>> getById(String id) {
    return FetchSingleRecord.<ManualBlockTemplate>forRecord(RECORD_TYPE)
      .using(manualBlockTemplatesClient)
      .mapTo(ManualBlockTemplate::from)
      .whenNotFound(failed(new RecordNotFoundFailure(RECORD_TYPE, id)))
      .fetch(id)
      .exceptionally(CommonFailures::failedDueToServerError);
  }
}
