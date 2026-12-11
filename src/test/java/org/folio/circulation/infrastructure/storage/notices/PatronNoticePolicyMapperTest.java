package org.folio.circulation.infrastructure.storage.notices;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.UUID;

import org.folio.circulation.domain.notice.PatronNoticePolicy;
import org.folio.circulation.support.ServerErrorFailure;
import org.folio.circulation.support.results.Result;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

class PatronNoticePolicyMapperTest {

  @ParameterizedTest
  @ValueSource(strings = {"Email", "SMS", "Print"})
  void acceptsNoticeFormatsOfPatronNoticePolicies(String format) {
    Result<PatronNoticePolicy> result = new PatronNoticePolicyMapper()
      .apply(policyWithLoanNotice(format));

    assertThat(result.succeeded(), is(true));
  }

  @ParameterizedTest
  @ValueSource(strings = {"None", "bogus"})
  void rejectsNoticeFormatsNotAllowedInPatronNoticePolicies(String format) {
    Result<PatronNoticePolicy> result = new PatronNoticePolicyMapper()
      .apply(policyWithLoanNotice(format));

    assertThat(result.failed(), is(true));
    assertThat(result.cause(), instanceOf(ServerErrorFailure.class));
    assertThat(((ServerErrorFailure) result.cause()).getReason(),
      containsString("unexpected notice format"));
  }

  private static JsonObject policyWithLoanNotice(String format) {
    return new JsonObject()
      .put("loanNotices", new JsonArray().add(new JsonObject()
        .put("templateId", UUID.randomUUID().toString())
        .put("format", format)
        .put("realTime", true)
        .put("sendOptions", new JsonObject()
          .put("sendWhen", "Check out")
          .put("sendHow", "Upon At"))));
  }
}
