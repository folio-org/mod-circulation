package org.folio.circulation.infrastructure.storage.notices;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.UUID;

import org.folio.circulation.domain.notice.NoticeFormat;
import org.folio.circulation.domain.notice.NoticeTiming;
import org.folio.circulation.domain.notice.schedule.ScheduledNotice;
import org.folio.circulation.domain.notice.schedule.ScheduledNoticeConfig;
import org.folio.circulation.domain.notice.schedule.TriggeringEvent;
import org.junit.jupiter.api.Test;

import io.vertx.core.json.JsonObject;

class JsonScheduledNoticeMapperTest {

  @Test
  void reminderNoticeWithFormatNoneIsMappedWithoutTemplateId() {
    ScheduledNotice notice = reminderNotice(null, NoticeFormat.NONE);

    JsonObject noticeConfig = JsonScheduledNoticeMapper.mapToJson(notice)
      .getJsonObject("noticeConfig");

    assertThat(noticeConfig.getString("format"), is("None"));
    assertThat(noticeConfig.containsKey("templateId"), is(false));
  }

  @Test
  void reminderNoticeWithFormatNoneIsMappedWithoutTemplateIdEvenIfConfigHasOne() {
    ScheduledNotice notice = reminderNotice(UUID.randomUUID().toString(), NoticeFormat.NONE);

    JsonObject noticeConfig = JsonScheduledNoticeMapper.mapToJson(notice)
      .getJsonObject("noticeConfig");

    assertThat(noticeConfig.getString("format"), is("None"));
    assertThat(noticeConfig.containsKey("templateId"), is(false));
  }

  @Test
  void reminderNoticeWithFormatEmailIsMappedWithTemplateId() {
    String templateId = UUID.randomUUID().toString();
    ScheduledNotice notice = reminderNotice(templateId, NoticeFormat.EMAIL);

    JsonObject noticeConfig = JsonScheduledNoticeMapper.mapToJson(notice)
      .getJsonObject("noticeConfig");

    assertThat(noticeConfig.getString("format"), is("Email"));
    assertThat(noticeConfig.getString("templateId"), is(templateId));
  }

  @Test
  void reminderNoticeWithFormatNoneIsReadWithoutTemplateId() {
    JsonObject json = JsonScheduledNoticeMapper.mapToJson(reminderNotice(null, NoticeFormat.NONE));

    ScheduledNoticeConfig config = JsonScheduledNoticeMapper.mapFromJson(json)
      .value().getConfiguration();

    assertThat(config.getFormat(), is(NoticeFormat.NONE));
    assertThat(config.getTemplateId(), is(nullValue()));
  }

  private static ScheduledNotice reminderNotice(String templateId, NoticeFormat format) {
    return new ScheduledNotice(UUID.randomUUID().toString(),
      UUID.randomUUID().toString(), null, UUID.randomUUID().toString(), null, null,
      TriggeringEvent.DUE_DATE_WITH_REMINDER_FEE,
      ZonedDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC),
      new ScheduledNoticeConfig(NoticeTiming.AFTER, null, templateId, format, true));
  }
}
