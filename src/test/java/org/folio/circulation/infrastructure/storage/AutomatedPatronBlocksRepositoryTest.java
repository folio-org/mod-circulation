package org.folio.circulation.infrastructure.storage;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static org.folio.circulation.support.results.Result.failed;
import static org.folio.circulation.support.results.Result.succeeded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.folio.circulation.support.Clients;
import org.folio.circulation.support.CollectionResourceClient;
import org.folio.circulation.support.ServerErrorFailure;
import org.folio.circulation.support.http.client.Response;
import org.folio.circulation.support.results.Result;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

class AutomatedPatronBlocksRepositoryTest {
  private static final String USER_A = UUID.randomUUID().toString();
  private static final String USER_B = UUID.randomUUID().toString();

  private final CollectionResourceClient singleClient = mock(CollectionResourceClient.class);
  private final CollectionResourceClient batchClient = mock(CollectionResourceClient.class);
  private final AutomatedPatronBlocksRepository repository = createRepository();

  private LogCapture logCapture;
  private org.apache.logging.log4j.core.Logger coreLogger;

  @BeforeEach
  void captureLogs() {
    logCapture = new LogCapture();
    logCapture.start();
    coreLogger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(
      AutomatedPatronBlocksRepository.class);
    coreLogger.addAppender(logCapture);
    coreLogger.setLevel(Level.INFO);
  }

  @AfterEach
  void releaseLogs() {
    coreLogger.removeAppender(logCapture);
    logCapture.stop();
  }

  @Test
  void shouldCorrelateResultsByUserIdAndNotByPosition() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(ok(
      success(USER_B, block(true, "renewals blocked")),
      success(USER_A))));

    var results = repository.findByUserIds(List.of(USER_A, USER_B)).join();

    assertTrue(results.get(USER_A).succeeded());
    assertTrue(results.get(USER_A).value().getBlocks().isEmpty());
    assertTrue(results.get(USER_B).succeeded());
    assertEquals(1, results.get(USER_B).value().getBlocks().size());
    assertTrue(results.get(USER_B).value().getBlocks().get(0).isBlockRenewal());
    assertEquals("renewals blocked", results.get(USER_B).value().getBlocks().get(0).getMessage());
  }

  @Test
  void shouldSendEachDistinctUserIdOnce() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(ok(
      success(USER_A), success(USER_B))));

    repository.findByUserIds(List.of(USER_A, USER_A, USER_B, USER_A)).join();

    var request = ArgumentCaptor.forClass(JsonObject.class);
    verify(batchClient, times(1)).post(request.capture());
    assertEquals(List.of(USER_A, USER_B), request.getValue().getJsonArray("userIds").getList());
  }

  @Test
  void shouldSplitDistinctUserIdsIntoRequestsOfAtMostOneThousand() {
    var userIds = userIds(2001);
    when(batchClient.post(any(JsonObject.class)))
      .thenAnswer(invocation -> completedFuture(okEchoing(invocation.getArgument(0))));

    var results = repository.findByUserIds(userIds).join();

    var requests = ArgumentCaptor.forClass(JsonObject.class);
    verify(batchClient, times(3)).post(requests.capture());
    List<Integer> sizes = new ArrayList<>();
    Set<String> sentIds = new HashSet<>();
    int totalSent = 0;
    for (JsonObject request : requests.getAllValues()) {
      List<String> ids = request.getJsonArray("userIds").getList();
      sizes.add(ids.size());
      sentIds.addAll(ids);
      totalSent += ids.size();
    }
    assertEquals(List.of(1000, 1000, 1), sizes);
    assertEquals(2001, totalSent);
    assertEquals(new HashSet<>(userIds), sentIds);
    assertEquals(2001, results.size());
    assertTrue(results.values().stream().allMatch(r -> r.succeeded()));
  }

  @Test
  void shouldNotCallBatchApiWhenThereAreNoUsableUserIds() {
    assertTrue(repository.findByUserIds(List.of()).join().isEmpty());
    assertTrue(repository.findByUserIds(null).join().isEmpty());
    assertTrue(repository.findByUserIds(Arrays.asList(null, "", "  ")).join().isEmpty());

    verifyNoInteractions(batchClient);
    verifyNoInteractions(singleClient);
  }

  @Test
  void shouldIsolateAnErrorResultFromSuccessfulPatrons() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(ok(
      error(USER_A), success(USER_B))));

    var results = repository.findByUserIds(List.of(USER_A, USER_B)).join();

    assertTrue(results.get(USER_A).failed());
    assertTrue(results.get(USER_B).succeeded());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("contractViolations")
  void shouldFailOnlyThePatronWhoseResultViolatesTheContract(String description,
    List<JsonObject> resultsForUserA) {

    var resultEntries = new ArrayList<>(resultsForUserA);
    resultEntries.add(success(USER_B));
    when(batchClient.post(any(JsonObject.class)))
      .thenReturn(completedFuture(ok(resultEntries.toArray(JsonObject[]::new))));

    var results = repository.findByUserIds(List.of(USER_A, USER_B)).join();

    assertTrue(results.get(USER_A).failed(), description);
    assertTrue(results.get(USER_A).cause() instanceof ServerErrorFailure, description);
    assertTrue(results.get(USER_B).succeeded(), description);
  }

  static Stream<Arguments> contractViolations() {
    return Stream.of(
      Arguments.of("missing result", List.of()),
      Arguments.of("duplicate results",
        List.of(success(USER_A), success(USER_A))),
      Arguments.of("result without userId",
        List.of(new JsonObject().put("status", "SUCCESS")
          .put("automatedPatronBlocks", new JsonArray()))),
      Arguments.of("unsupported status",
        List.of(new JsonObject().put("userId", USER_A).put("status", "PENDING"))),
      Arguments.of("SUCCESS without automatedPatronBlocks",
        List.of(new JsonObject().put("userId", USER_A).put("status", "SUCCESS"))),
      Arguments.of("ERROR without error",
        List.of(new JsonObject().put("userId", USER_A).put("status", "ERROR"))),
      Arguments.of("SUCCESS with malformed blocks",
        List.of(new JsonObject().put("userId", USER_A).put("status", "SUCCESS")
          .put("automatedPatronBlocks", new JsonArray().add("not an object")))),
      Arguments.of("block without blockRenewals",
        List.of(success(USER_A, block(true, "message").put("blockRenewals", (Boolean) null)))),
      Arguments.of("block with absent blockRenewals",
        List.of(success(USER_A, withoutField(block(true, "message"), "blockRenewals")))),
      Arguments.of("block with non-boolean blockRenewals",
        List.of(success(USER_A, block(true, "message").put("blockRenewals", "true")))),
      Arguments.of("block without message",
        List.of(success(USER_A, withoutField(block(true, "message"), "message")))),
      Arguments.of("block with null message",
        List.of(success(USER_A, block(true, null)))),
      Arguments.of("block with non-string message",
        List.of(success(USER_A, block(true, "message").put("message", 5)))),
      Arguments.of("invalid block after a valid one",
        List.of(success(USER_A, block(false, "ok"),
          withoutField(block(true, "message"), "blockRenewals")))));
  }

  @Test
  void shouldNotRequireFieldsTheBulkRenewalDoesNotUse() {
    var minimalBlock = new JsonObject().put("blockRenewals", true).put("message", "blocked");
    when(batchClient.post(any(JsonObject.class)))
      .thenReturn(completedFuture(ok(success(USER_A, minimalBlock), success(USER_B))));

    var results = repository.findByUserIds(List.of(USER_A, USER_B)).join();

    assertTrue(results.get(USER_A).succeeded());
    assertEquals(1, results.get(USER_A).value().getBlocks().size());
    assertTrue(results.get(USER_A).value().getBlocks().get(0).isBlockRenewal());
    assertTrue(results.get(USER_B).value().getBlocks().isEmpty());
  }

  @Test
  void shouldNameTheOffendingBlockAndFieldInTheLog() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(ok(
      success(USER_A, block(false, "ok"), withoutField(block(true, "m"), "blockRenewals")))));

    repository.findByUserIds(List.of(USER_A)).join();

    assertTrue(logCapture.hasMessageContaining("automatedPatronBlocks[1]"));
    assertTrue(logCapture.hasMessageContaining("blockRenewals"));
  }

  @Test
  void shouldFailEveryPatronOfAFailedRequestAndStillProcessOtherChunks() {
    var userIds = userIds(1001);
    var lastUserId = userIds.get(1000);
    when(batchClient.post(any(JsonObject.class))).thenReturn(
      completedFuture(failed(new ServerErrorFailure("batch endpoint unavailable"))),
      completedFuture(ok(success(lastUserId))));

    var results = repository.findByUserIds(userIds).join();

    verify(batchClient, times(2)).post(any(JsonObject.class));
    assertEquals(1001, results.size());
    assertTrue(results.get(lastUserId).succeeded());
    assertEquals(1000L, results.values().stream().filter(Result::failed).count());
    assertTrue(results.get(userIds.get(0)).failed());
    verifyNoInteractions(singleClient);
  }

  @Test
  void shouldFailPatronsWhenBatchApiReturnsNonOkStatus() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(
      succeeded(new Response(500, "boom", "text/plain"))));

    var results = repository.findByUserIds(List.of(USER_A, USER_B)).join();

    assertTrue(results.get(USER_A).failed());
    assertTrue(results.get(USER_B).failed());
  }

  @Test
  void shouldLogReasonWhenWholeBatchRequestFails() {
    when(batchClient.post(any(JsonObject.class)))
      .thenReturn(completedFuture(failed(new ServerErrorFailure("batch endpoint unavailable"))));

    repository.findByUserIds(List.of(USER_A, USER_B)).join();

    assertTrue(logCapture.hasMessageContaining("batch endpoint unavailable"));
    assertTrue(logCapture.hasMessageContaining("2 patrons"));
  }

  @Test
  void shouldLogStatusWhenBatchApiReturnsNonOkStatus() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(
      succeeded(new Response(503, "unavailable", "text/plain"))));

    repository.findByUserIds(List.of(USER_A)).join();

    assertTrue(logCapture.hasMessageContaining("503"));
  }

  @Test
  void shouldLogReasonWhenBatchRequestCompletesExceptionally() {
    when(batchClient.post(any(JsonObject.class)))
      .thenReturn(failedFuture(new IllegalStateException("connection reset")));

    repository.findByUserIds(List.of(USER_A)).join();

    assertTrue(logCapture.hasMessageContaining("connection reset"));
  }

  @Test
  void shouldFailPatronsWhenBatchRequestCompletesExceptionally() {
    when(batchClient.post(any(JsonObject.class)))
      .thenReturn(failedFuture(new IllegalStateException("connection reset")));

    var results = repository.findByUserIds(List.of(USER_A)).join();

    assertTrue(results.get(USER_A).failed());
  }

  @Test
  void shouldFailPatronsWhenResponseBodyIsNotJson() {
    when(batchClient.post(any(JsonObject.class))).thenReturn(completedFuture(
      succeeded(new Response(200, "<html>not json</html>", "text/html"))));

    var results = repository.findByUserIds(List.of(USER_A)).join();

    assertTrue(results.get(USER_A).failed());
  }

  @Test
  void shouldKeepSinglePatronLookupOnSingleEndpointOnly() {
    repository.findByUserId(null).join();

    verifyNoInteractions(batchClient);
    assertFalse(repository.findByUserIds(List.of()).isCompletedExceptionally());
  }

  private AutomatedPatronBlocksRepository createRepository() {
    var clients = mock(Clients.class);
    when(clients.automatedPatronBlocksClient()).thenReturn(singleClient);
    when(clients.automatedPatronBlocksBatchClient()).thenReturn(batchClient);

    return new AutomatedPatronBlocksRepository(clients);
  }

  private static List<String> userIds(int count) {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ids.add(UUID.randomUUID().toString());
    }
    return ids;
  }

  private static JsonObject block(boolean blockRenewals, String message) {
    return new JsonObject()
      .put("patronBlockConditionId", UUID.randomUUID().toString())
      .put("blockBorrowing", false)
      .put("blockRenewals", blockRenewals)
      .put("blockRequests", false)
      .put("message", message);
  }

  private static JsonObject withoutField(JsonObject json, String field) {
    json.remove(field);
    return json;
  }

  private static JsonObject success(String userId, JsonObject... blocks) {
    return new JsonObject()
      .put("userId", userId)
      .put("status", "SUCCESS")
      .put("automatedPatronBlocks", new JsonArray(List.of(blocks)));
  }

  private static JsonObject error(String userId) {
    return new JsonObject()
      .put("userId", userId)
      .put("status", "ERROR")
      .put("error", new JsonObject()
        .put("message", "Failed to retrieve patron summary")
        .put("type", "InternalError")
        .put("code", "SUMMARY_RETRIEVAL_FAILED"));
  }

  private static Result<Response> ok(JsonObject... results) {
    var body = new JsonObject()
      .put("results", new JsonArray(List.of(results)))
      .put("totalRecords", results.length);

    return succeeded(new Response(200, body.encode(), "application/json"));
  }

  private static Result<Response> okEchoing(JsonObject request) {
    List<String> ids = request.getJsonArray("userIds").getList();

    return ok(ids.stream().map(id -> success(id)).toArray(JsonObject[]::new));
  }

  private static final class LogCapture extends AbstractAppender {
    private final List<String> messages = new ArrayList<>();

    private LogCapture() {
      super("AutomatedPatronBlocksRepositoryTestAppender", null,
        PatternLayout.createDefaultLayout(), false, Property.EMPTY_ARRAY);
    }

    @Override
    public void append(LogEvent event) {
      messages.add(event.getMessage().getFormattedMessage());
    }

    private boolean hasMessageContaining(String fragment) {
      return messages.stream().anyMatch(message -> message.contains(fragment));
    }
  }
}
