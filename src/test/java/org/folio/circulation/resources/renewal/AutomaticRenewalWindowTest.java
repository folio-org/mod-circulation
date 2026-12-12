package org.folio.circulation.resources.renewal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalTime;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.json.JsonObject;

class AutomaticRenewalWindowTest {
  @ParameterizedTest
  @CsvSource({
    "00:00,06:30,00:00,true", "00:00,06:30,06:29,true", "00:00,06:30,06:30,false",
    "09:00,17:00,08:59,false", "09:00,17:00,09:00,true", "09:00,17:00,17:00,false",
    "22:00,05:00,21:59,false", "22:00,05:00,22:00,true", "22:00,05:00,23:59,true",
    "22:00,05:00,00:00,true", "22:00,05:00,04:59,true", "22:00,05:00,05:00,false"
  })
  void evaluatesBoundariesAndMidnight(String start, String end, String now, boolean inside) {
    assertEquals(inside, AutomaticRenewalWindow.from(new JsonObject()
      .put("startTime", start).put("endTime", end)).contains(LocalTime.parse(now)));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"6:30", "24:00", "12:60", "06:30:00", "00:00", " 06:30"})
  void rejectsInvalidOrEqualTimes(String end) {
    JsonObject setting = new JsonObject().put("startTime", "00:00").put("endTime", end);
    assertThrows(IllegalArgumentException.class, () -> AutomaticRenewalWindow.from(setting));
  }
}
