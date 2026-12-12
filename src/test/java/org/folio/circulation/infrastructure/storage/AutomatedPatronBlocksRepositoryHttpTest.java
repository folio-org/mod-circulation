package org.folio.circulation.infrastructure.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import io.vertx.core.http.HttpServer;
import org.folio.circulation.support.Clients;
import org.folio.circulation.support.http.server.WebContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

@ExtendWith(VertxExtension.class)
class AutomatedPatronBlocksRepositoryHttpTest {

  @Test
  void shouldPostDistinctUserIdsToBatchEndpointAndMapResultsByUserId(Vertx vertx,
    VertxTestContext testContext) {

    var blockedUser = UUID.randomUUID().toString();
    var freeUser = UUID.randomUUID().toString();
    var received = new CopyOnWriteArrayList<JsonObject>();

    // answers in reverse order on purpose: correlation must not depend on position
    startStub(vertx, received, request -> {
      List<String> ids = request.getJsonArray("userIds").getList();
      var results = new JsonArray();
      for (int i = ids.size() - 1; i >= 0; i--) {
        var blocks = new JsonArray();
        if (ids.get(i).equals(blockedUser)) {
          blocks.add(new JsonObject()
            .put("patronBlockConditionId", UUID.randomUUID().toString())
            .put("blockBorrowing", false)
            .put("blockRenewals", true)
            .put("blockRequests", false)
            .put("message", "Patron has reached maximum allowed number of items charged out"));
        }
        results.add(new JsonObject().put("userId", ids.get(i)).put("status", "SUCCESS")
          .put("automatedPatronBlocks", blocks));
      }
      return new JsonObject().put("results", results).put("totalRecords", results.size());
    }).onComplete(testContext.succeeding(port -> repository(vertx, port)
      .findByUserIds(List.of(blockedUser, freeUser, blockedUser))
      .whenComplete((results, error) -> testContext.verify(() -> {
        assertEquals(null, error);
        assertEquals(1, received.size());
        assertEquals(List.of(blockedUser, freeUser),
          received.get(0).getJsonArray("userIds").getList());
        assertTrue(results.get(blockedUser).value().getBlocks().get(0).isBlockRenewal());
        assertTrue(results.get(freeUser).value().getBlocks().isEmpty());
        testContext.completeNow();
      }))));
  }

  @Test
  void shouldSplitMoreThanOneThousandDistinctUserIdsIntoSeparateHttpRequests(Vertx vertx,
    VertxTestContext testContext) {

    List<String> userIds = new ArrayList<>();
    for (int i = 0; i < 1001; i++) {
      userIds.add(UUID.randomUUID().toString());
    }
    var received = new CopyOnWriteArrayList<JsonObject>();

    startStub(vertx, received, request -> {
      var results = new JsonArray();
      request.getJsonArray("userIds").forEach(id -> results.add(new JsonObject()
        .put("userId", id).put("status", "SUCCESS").put("automatedPatronBlocks", new JsonArray())));
      return new JsonObject().put("results", results).put("totalRecords", results.size());
    }).onComplete(testContext.succeeding(port -> repository(vertx, port)
      .findByUserIds(userIds)
      .whenComplete((results, error) -> testContext.verify(() -> {
        assertEquals(null, error);
        assertEquals(2, received.size());
        assertEquals(1000, received.get(0).getJsonArray("userIds").size());
        assertEquals(1, received.get(1).getJsonArray("userIds").size());

        var sent = new HashSet<String>();
        received.forEach(request -> request.getJsonArray("userIds")
          .forEach(id -> assertTrue(sent.add((String) id), "id sent more than once")));
        assertEquals(new HashSet<>(userIds), sent);
        assertEquals(1001, results.size());
        assertTrue(results.values().stream().allMatch(r -> r.succeeded()));
        testContext.completeNow();
      }))));
  }

  private static io.vertx.core.Future<Integer> startStub(Vertx vertx,
    List<JsonObject> received,
    java.util.function.Function<JsonObject, JsonObject> responder) {

    var router = Router.router(vertx);

    router.post("/automated-patron-blocks/batch")
      .handler(BodyHandler.create())
      .handler(routingContext -> {
        var request = routingContext.body().asJsonObject();
        received.add(request);
        routingContext.response()
          .setStatusCode(200)
          .putHeader("content-type", "application/json")
          .end(responder.apply(request).encode());
      });

    return vertx.createHttpServer()
      .requestHandler(router)
      .listen(0)
      .map(HttpServer::actualPort);
  }

  private static AutomatedPatronBlocksRepository repository(Vertx vertx, int port) {
    var context = new WebContext(Map.of(
      "x-okapi-url", "http://localhost:" + port,
      "x-okapi-tenant", "test_tenant",
      "x-okapi-token", "test-token",
      "x-okapi-user-id", UUID.randomUUID().toString(),
      "x-okapi-request-id", UUID.randomUUID().toString()),
      vertx.getOrCreateContext());

    return new AutomatedPatronBlocksRepository(Clients.create(context, vertx.createHttpClient()));
  }
}
