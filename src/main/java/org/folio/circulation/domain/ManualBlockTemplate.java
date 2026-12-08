package org.folio.circulation.domain;

import static org.folio.circulation.support.json.JsonPropertyFetcher.getBooleanProperty;
import static org.folio.circulation.support.json.JsonPropertyFetcher.getObjectProperty;
import static org.folio.circulation.support.json.JsonPropertyFetcher.getProperty;

import io.vertx.core.json.JsonObject;
import lombok.Builder;
import lombok.Getter;

/**
 * Manual patron block template (Settings > Users > Patron blocks > Templates), stored by
 * mod-feesfines. Only {@code name} is required by the schema; the block actions are optional and
 * count as "not blocked" when missing.
 */
@Getter
@Builder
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

    return ManualBlockTemplate.builder()
      .name(getProperty(representation, "name"))
      .code(getProperty(representation, "code"))
      .desc(getProperty(representation, "desc"))
      .blockDesc(getProperty(blockTemplate, "desc"))
      .patronMessage(getProperty(blockTemplate, "patronMessage"))
      .borrowing(getBooleanProperty(blockTemplate, "borrowing"))
      .renewals(getBooleanProperty(blockTemplate, "renewals"))
      .requests(getBooleanProperty(blockTemplate, "requests"))
      .build();
  }
}
