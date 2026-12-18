package org.folio.circulation.descriptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

class BulkRenewalModuleDescriptorTest {
  private static final String BATCH_PERMISSION =
    "patron-blocks.automated-patron-blocks.batch.post";
  private static final String BULK_RENEW_PATH = "/circulation/bulk-renew-open-loans";

  private static JsonObject descriptor;

  @BeforeAll
  static void loadDescriptor() throws IOException {
    descriptor = new JsonObject(
      Files.readString(Path.of("descriptors/ModuleDescriptor-template.json")));
  }

  @Test
  void shouldRequireAutomatedPatronBlocksInterfaceWithBatchEndpoint() {
    List<String> versions = new ArrayList<>();

    for (Object entry : descriptor.getJsonArray("requires")) {
      var required = (JsonObject) entry;

      if ("automated-patron-blocks".equals(required.getString("id"))) {
        versions.add(required.getString("version"));
      }
    }

    assertEquals(List.of("0.2"), versions);
  }

  @Test
  void shouldRequestBatchModulePermissionForBulkRenewal() {
    var permissions = modulePermissions(BULK_RENEW_PATH);

    assertTrue(permissions.contains(BATCH_PERMISSION));
    assertTrue(permissions.contains("circulation.renew-loan.all"));
  }

  @Test
  void shouldNotChangeModulePermissionsOfSingleLoanRenewal() {
    for (String path : List.of("/circulation/renew-by-barcode", "/circulation/renew-by-id")) {
      var permissions = modulePermissions(path);

      assertEquals(List.of("circulation.renew-loan.all"), permissions);
      assertFalse(permissions.contains(BATCH_PERMISSION));
    }
  }

  private static List<String> modulePermissions(String pathPattern) {
    List<String> permissions = new ArrayList<>();

    for (Object providedEntry : descriptor.getJsonArray("provides")) {
      var provided = (JsonObject) providedEntry;

      for (Object handlerEntry : provided.getJsonArray("handlers", new JsonArray())) {
        var handler = (JsonObject) handlerEntry;

        if (pathPattern.equals(handler.getString("pathPattern"))) {
          for (Object permission : handler.getJsonArray("modulePermissions", new JsonArray())) {
            permissions.add(String.valueOf(permission));
          }
        }
      }
    }

    return permissions;
  }
}
