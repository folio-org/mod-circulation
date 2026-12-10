package org.folio.circulation.resources.renewal;

import java.time.LocalTime;
import java.util.regex.Pattern;

import io.vertx.core.json.JsonObject;

/** Daily tenant-local window; start is inclusive and end is exclusive. */
record AutomaticRenewalWindow(LocalTime start, LocalTime end) {
  static final String SETTING_NAME = "automaticRenewalTimeWindow";
  private static final Pattern TIME_FORMAT = Pattern.compile("(?:[01]\\d|2[0-3]):[0-5]\\d");

  static AutomaticRenewalWindow from(JsonObject value) {
    LocalTime start = parse(value.getString("startTime"));
    LocalTime end = parse(value.getString("endTime"));
    if (start.equals(end)) {
      throw new IllegalArgumentException("Automatic renewal start and end times must differ");
    }
    return new AutomaticRenewalWindow(start, end);
  }

  private static LocalTime parse(String time) {
    if (time == null || !TIME_FORMAT.matcher(time).matches()) {
      throw new IllegalArgumentException("Automatic renewal times must use HH:mm");
    }
    return LocalTime.parse(time);
  }

  boolean contains(LocalTime time) {
    return start.isBefore(end)
      ? !time.isBefore(start) && time.isBefore(end)
      : !time.isBefore(start) || time.isBefore(end);
  }
}
