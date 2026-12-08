package org.folio.circulation.domain;

import static org.folio.circulation.support.json.JsonPropertyWriter.write;

import io.vertx.core.json.JsonObject;
import lombok.Builder;
import lombok.Getter;

/**
 * Manual patron block to be created in mod-feesfines ({@code /manualblocks}).
 * For reading blocks during validation see {@link UserManualBlock}.
 */
@Builder
public class ManualBlock {
  private static final String TYPE_MANUAL = "Manual";

  @Getter
  private final String id;
  private final String userId;
  private final String desc;
  private final String code;
  private final String patronMessage;
  private final String staffInformation;
  private final boolean borrowing;
  private final boolean renewals;
  private final boolean requests;

  public JsonObject toJson() {
    final JsonObject json = new JsonObject()
      .put("id", id)
      .put("type", TYPE_MANUAL)
      .put("userId", userId)
      .put("desc", desc)
      .put("borrowing", borrowing)
      .put("renewals", renewals)
      .put("requests", requests);

    write(json, "code", code);
    write(json, "patronMessage", patronMessage);
    write(json, "staffInformation", staffInformation);

    return json;
  }
}
