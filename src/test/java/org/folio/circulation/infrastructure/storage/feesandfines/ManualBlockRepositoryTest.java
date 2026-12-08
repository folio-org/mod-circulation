package org.folio.circulation.infrastructure.storage.feesandfines;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.folio.circulation.support.results.Result.succeeded;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.http.client.Response;
import org.folio.circulation.support.results.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.json.JsonObject;

class ManualBlockRepositoryTest {
  private final String blockId = UUID.randomUUID().toString();
  private final JsonObject block = new JsonObject()
    .put("id", blockId)
    .put("userId", UUID.randomUUID().toString())
    .put("desc", "Blocked")
    .put("borrowing", true);

  private CollectionResourceClient client;
  private ManualBlockRepository repository;

  @BeforeEach
  void setUp() {
    Clients clients = mock(Clients.class);
    client = mock(CollectionResourceClient.class);
    when(clients.userManualBlocksStorageClient()).thenReturn(client);
    repository = new ManualBlockRepository(clients);
  }

  @Test
  void createsBlockWithoutCheckingFirst() {
    when(client.post(any(JsonObject.class))).thenReturn(response(201));

    assertThat(createIfAbsent().succeeded(), is(true));

    verify(client).post(block);
    verify(client, never()).get(anyString());
  }

  @Test
  void succeedsWhenRejectedBlockAlreadyExists() {
    when(client.post(any(JsonObject.class))).thenReturn(response(400));
    when(client.get(blockId)).thenReturn(response(200));

    assertThat(createIfAbsent().succeeded(), is(true));
  }

  @ParameterizedTest
  @ValueSource(ints = {404, 500})
  void failsWithRejectionWhenRejectedBlockIsNotFound(int getStatus) {
    when(client.post(any(JsonObject.class))).thenReturn(response(400, "Unable to process"));
    when(client.get(blockId)).thenReturn(response(getStatus));

    final Result<Void> result = createIfAbsent();

    assertThat(result.failed(), is(true));
    assertThat(result.cause().toString(), containsString("Unable to process"));
  }

  @Test
  void failsWithoutCheckingWhenCreatingFails() {
    when(client.post(any(JsonObject.class))).thenReturn(response(500));

    assertThat(createIfAbsent().failed(), is(true));
    verify(client, never()).get(anyString());
  }

  private Result<Void> createIfAbsent() {
    return repository.createIfAbsent(block).join();
  }

  private static CompletableFuture<Result<Response>> response(int status) {
    return response(status, "");
  }

  private static CompletableFuture<Result<Response>> response(int status, String body) {
    return completedFuture(succeeded(new Response(status, body, "text/plain")));
  }
}
