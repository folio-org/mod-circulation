package org.folio.circulation.domain;

import static org.folio.circulation.support.json.JsonPropertyFetcher.getBooleanProperty;
import static org.folio.circulation.support.json.JsonPropertyFetcher.getObjectProperty;
import static org.folio.circulation.support.json.JsonPropertyFetcher.getProperty;

import io.vertx.core.json.JsonObject;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ManualBlockTemplate {
  private final String name;
  private final String code;
  private final String desc;
  private final String blockDesc;
  private final String patronMessage;
  private final boolean borrowing;
  private final boolean renewals;
  private final boolean requests;

  public static ManualBlockTemplate from(JsonObject representation) {
    final JsonObject blockTemplate = getObjectProperty(representation, "blockTemplate");

    return new ManualBlockTemplate(
      getProperty(representation, "name"),
      getProperty(representation, "code"),
      getProperty(representation, "desc"),
      getProperty(blockTemplate, "desc"),
      getProperty(blockTemplate, "patronMessage"),
      getBooleanProperty(blockTemplate, "borrowing"),
      getBooleanProperty(blockTemplate, "renewals"),
      getBooleanProperty(blockTemplate, "requests"));
  }
}
