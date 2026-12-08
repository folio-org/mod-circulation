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
import java.util.concurrent.TimeUnit;

import org.folio.circulation.domain.ManualBlock;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.http.client.Response;
import org.folio.circulation.support.results.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.vertx.core.json.JsonObject;

class ManualBlockRepositoryTest {
  private static final int TIMEOUT_SECONDS = 2;

  private final ManualBlock block = ManualBlock.builder()
    .id(UUID.randomUUID().toString())
    .userId(UUID.randomUUID().toString())
    .desc("Blocked")
    .borrowing(true)
    .build();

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
  void createsBlockWithoutCheckingFirst() throws Exception {
    when(client.post(any(JsonObject.class))).thenReturn(response(201));

    assertThat(createIfAbsent().succeeded(), is(true));

    ArgumentCaptor<JsonObject> body = ArgumentCaptor.forClass(JsonObject.class);
    verify(client).post(body.capture());
    assertThat(body.getValue().getString("id"), is(block.getId()));
    assertThat(body.getValue().getString("type"), is("Manual"));
    verify(client, never()).get(anyString());
  }

  @Test
  void succeedsWhenRejectedBlockAlreadyExists() throws Exception {
    when(client.post(any(JsonObject.class))).thenReturn(response(400));
    when(client.get(block.getId())).thenReturn(response(200));

    assertThat(createIfAbsent().succeeded(), is(true));
  }

  @Test
  void failsWhenCreatingIsRejectedAndBlockDoesNotExist() throws Exception {
    when(client.post(any(JsonObject.class))).thenReturn(response(400, "Unable to process"));
    when(client.get(block.getId())).thenReturn(response(404));

    final Result<Void> result = createIfAbsent();

    assertThat(result.failed(), is(true));
    assertThat(result.cause().toString(), containsString("Unable to process"));
  }

  @Test
  void keepsRejectionAsFailureWhenCheckingAfterRejectionFails() throws Exception {
    when(client.post(any(JsonObject.class))).thenReturn(response(400, "Unable to process"));
    when(client.get(block.getId())).thenReturn(response(500));

    final Result<Void> result = createIfAbsent();

    assertThat(result.failed(), is(true));
    assertThat(result.cause().toString(), containsString("Unable to process"));
  }

  @Test
  void failsWithoutCheckingWhenCreatingFails() throws Exception {
    when(client.post(any(JsonObject.class))).thenReturn(response(500));

    assertThat(createIfAbsent().failed(), is(true));
    verify(client, never()).get(anyString());
  }

  @Test
  void returnsExceptionAsFailedResult() throws Exception {
    when(client.post(any(JsonObject.class)))
      .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection reset")));

    final Result<Void> result = createIfAbsent();

    assertThat(result.failed(), is(true));
    assertThat(result.cause().toString(), containsString("Connection reset"));
  }

  private Result<Void> createIfAbsent() throws Exception {
    return repository.createIfAbsent(block).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  private static CompletableFuture<Result<Response>> response(int status) {
    return response(status, "");
  }

  private static CompletableFuture<Result<Response>> response(int status, String body) {
    return completedFuture(succeeded(new Response(status, body, "text/plain")));
  }
}
