package api.loans;

import api.support.APITests;
import api.support.builders.ChangeDueDateRequestBuilder;
import api.support.builders.CheckOutByBarcodeRequestBuilder;
import api.support.builders.DeclareItemLostRequestBuilder;
import api.support.builders.FeeFineOwnerBuilder;
import api.support.builders.HoldingBuilder;
import api.support.builders.ItemBuilder;
import api.support.builders.OverdueFinePolicyWithReminderFeesBuilder;
import api.support.fakes.FakeStorageModule;
import api.support.http.IndividualResource;
import api.support.http.ItemResource;
import api.support.http.ResourceClient;
import api.support.http.UserResource;
import io.vertx.core.json.JsonObject;
import org.folio.circulation.support.utils.DateFormatUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static api.support.fixtures.CalendarExamples.CASE_FIRST_DAY_CLOSED_FOLLOWING_OPEN;
import static api.support.fixtures.CalendarExamples.FIRST_DAY;
import static api.support.fixtures.ItemExamples.basedUponSmallAngryPlanet;
import static api.support.utl.PatronNoticeTestHelper.verifyNumberOfPublishedEvents;
import static api.support.utl.PatronNoticeTestHelper.verifyNumberOfScheduledNotices;
import static api.support.utl.PatronNoticeTestHelper.verifyNumberOfSentNotices;
import static io.vertx.core.http.HttpMethod.GET;
import static io.vertx.core.http.HttpMethod.POST;
import static java.time.ZoneOffset.UTC;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.waitAtMost;
import static org.folio.HttpStatus.HTTP_INTERNAL_SERVER_ERROR;
import static org.folio.circulation.domain.representations.logs.LogEventType.NOTICE_ERROR;
import static org.folio.circulation.support.utils.ClockUtil.getZonedDateTime;
import static org.folio.circulation.support.utils.DateTimeUtil.atStartOfDay;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/**
 * Manual patron blocks created by reminder fee sequences that have a block template
 * (UICIRC-1389 / CIRC-2717).
 */
class ReminderFeePatronBlockTests extends APITests {
  private static final String REMINDER_FEE_TYPE = "Reminder fee";

  private final ResourceClient manualBlocksClient = ResourceClient.forManualBlocks();
  private final ResourceClient manualBlockTemplatesClient =
    ResourceClient.forManualBlockTemplates();

  private ItemResource item;
  private UserResource borrower;
  private UUID borrowingBlockTemplateId;
  private UUID requestsBlockTemplateId;

  @BeforeEach
  void beforeEach() {
    HoldingBuilder holdingsBuilder = itemsFixture.applyCallNumberHoldings(
      "CN", "Prefix", "Suffix", Collections.singletonList("CopyNumbers"));

    final UUID servicePointId = servicePointsFixture.cd1().getId();
    final IndividualResource homeLocation = locationsFixture.basedUponExampleLocation(
      location -> location.withPrimaryServicePoint(servicePointId));

    ItemBuilder itemBuilder = basedUponSmallAngryPlanet(
      materialTypesFixture.book().getId(),
      loanTypesFixture.canCirculate().getId())
      .withPermanentLocation(homeLocation);

    JsonObject servicePointOwner = new JsonObject()
      .put("value", homeLocation.getJson().getString("primaryServicePoint"))
      .put("label", "label");
    feeFineOwnersClient.create(new FeeFineOwnerBuilder()
      .withId(UUID.randomUUID())
      .withOwner("fee-fine-owner")
      .withServicePointOwner(Collections.singletonList(servicePointOwner)));

    item = itemsFixture.basedUponSmallAngryPlanet(itemBuilder, holdingsBuilder);
    borrower = usersFixture.steve();

    templateFixture.createDummyNoticeTemplate(overdueFinePoliciesFixture.FIRST_REMINDER_TEMPLATE_ID);
    templateFixture.createDummyNoticeTemplate(overdueFinePoliciesFixture.SECOND_REMINDER_TEMPLATE_ID);
    templateFixture.createDummyNoticeTemplate(overdueFinePoliciesFixture.THIRD_REMINDER_TEMPLATE_ID);

    borrowingBlockTemplateId = createBlockTemplate("Reminder block", "RB", null,
      new JsonObject()
        .put("desc", "Blocked because of reminder fees")
        .put("patronMessage", "Please return your overdue items")
        .put("borrowing", true)
        .put("renewals", true)
        .put("requests", false));

    requestsBlockTemplateId = createBlockTemplate("Requests block", null, null,
      new JsonObject().put("requests", true));
  }

  @Test
  void willCreateBlockFromTemplateWhenSequenceIsReached() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    verifyNumberOfSentNotices(1);
    waitAtMost(1, SECONDS).until(this::reminderFees, hasSize(1));
    JsonObject block = waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1)).get(0);

    assertThat(block.getString("type"), is("Manual"));
    assertThat(block.getString("userId"), is(borrower.getId().toString()));
    assertThat(block.getString("desc"), is("Blocked because of reminder fees"));
    assertThat(block.getString("code"), is("RB"));
    assertThat(block.getString("patronMessage"), is("Please return your overdue items"));
    assertThat(block.getBoolean("borrowing"), is(true));
    assertThat(block.getBoolean("renewals"), is(true));
    assertThat(block.getBoolean("requests"), is(false));
    assertThat(block.getString("staffInformation"),
      is("Reminder fee sequence 1: The Long Way to a Small, Angry Planet (036000291452)"));
    assertThat(block.containsKey("expirationDate"), is(false));
    verifyNumberOfPublishedEvents(NOTICE_ERROR, 0);
  }

  @Test
  void willCreateBlockForSequenceWithZeroFee() {
    final String loanId = checkOutWithPolicy(null, requestsBlockTemplateId, null);
    ZonedDateTime runTime = firstReminderRunTime(loanId);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(runTime);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      nextReminderRunTime(runTime));

    verifyNumberOfSentNotices(2);
    waitAtMost(1, SECONDS).until(this::reminderFees, hasSize(1));
    JsonObject block = waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1)).get(0);

    assertThat(block.getString("desc"), is("Requests block"));
    assertThat(block.getBoolean("requests"), is(true));
    assertThat(block.getBoolean("borrowing"), is(false));
    assertThat(block.getBoolean("renewals"), is(false));
    assertThat(block.containsKey("code"), is(false));
    assertThat(block.getString("staffInformation"), is(
      "Reminder fee sequence 2: The Long Way to a Small, Angry Planet (036000291452)"));
  }

  @Test
  void willKeepExistingBlocksWhenSequenceHasNoBlockTemplate() {
    final JsonObject unrelatedBlock = manualBlocksClient.create(new JsonObject()
      .put("id", UUID.randomUUID().toString())
      .put("type", "Manual")
      .put("userId", borrower.getId().toString())
      .put("desc", "Unrelated block")).getJson();

    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    ZonedDateTime runTime = firstReminderRunTime(loanId);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(runTime);
    waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(2));

    // Sequences 2 and 3 have "No block"
    runTime = nextReminderRunTime(runTime);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(runTime);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      nextReminderRunTime(runTime));

    verifyNumberOfSentNotices(3);
    verifyNumberOfScheduledNotices(0);
    waitAtMost(1, SECONDS).until(this::reminderFees, hasSize(2));
    assertThat(manualBlocksClient.getAll(), hasSize(2));
    assertThat(manualBlocksClient.getById(UUID.fromString(unrelatedBlock.getString("id")))
      .getJson().getString("desc"), is("Unrelated block"));
  }

  @Test
  void willCreateSeparateBlockForEachSequenceWithBlockTemplate() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, requestsBlockTemplateId,
      null);
    ZonedDateTime runTime = firstReminderRunTime(loanId);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(runTime);
    waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1));
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      nextReminderRunTime(runTime));

    final List<JsonObject> blocks = waitAtMost(1, SECONDS)
      .until(manualBlocksClient::getAll, hasSize(2));
    assertThat(blocks.get(0).getString("id"), is(not(blocks.get(1).getString("id"))));
    verifyNumberOfPublishedEvents(NOTICE_ERROR, 0);
  }

  @Test
  void willNotCreateBlockWhenNoSequenceHasBlockTemplate() {
    final String loanId = checkOutWithPolicy(null, null, null);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    verifyNumberOfSentNotices(1);
    waitAtMost(1, SECONDS).until(this::reminderFees, hasSize(1));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willNotCreateSecondBlockWhenSameSequenceIsReachedAgain() {
    final String loanId = checkOutWithPolicy(requestsBlockTemplateId, null, null);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));
    waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1));

    // Changing the due date resets the reminders, so sequence 1 is reached a second time
    changeDueDateFixture.changeDueDate(new ChangeDueDateRequestBuilder()
      .forLoan(loanId)
      .withDueDate(getZonedDateTime().plusWeeks(3)));
    waitAtMost(1, SECONDS).until(scheduledNoticesClient::getAll, hasSize(1));
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    verifyNumberOfSentNotices(2);
    waitAtMost(1, SECONDS).until(this::reminderFees, hasSize(2));
    assertThat(manualBlocksClient.getAll(), hasSize(1));
  }

  @Test
  void willUseTemplateDescriptionWhenBlockTemplateHasNoDescription() {
    final UUID templateId = createBlockTemplate("Template name", null, "Template description",
      new JsonObject().put("borrowing", true));

    final String loanId = checkOutWithPolicy(templateId, null, null);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    JsonObject block = waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1)).get(0);
    assertThat(block.getString("desc"), is("Template description"));
  }

  @Test
  void willUseTemplateNameWhenTemplateHasNoDescriptionAtAll() {
    final UUID templateId = createBlockTemplate("Template name", null, null, null);

    final String loanId = checkOutWithPolicy(templateId, null, null);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    JsonObject block = waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1)).get(0);
    assertThat(block.getString("desc"), is("Template name"));
    assertThat(block.getBoolean("borrowing"), is(false));
    assertThat(block.getBoolean("renewals"), is(false));
    assertThat(block.getBoolean("requests"), is(false));
  }

  @Test
  void willNotPrintMissingBarcodeInStaffInformation() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    // Items without a barcode cannot be checked out, but the barcode can be removed afterwards
    final JsonObject itemWithoutBarcode = itemsClient.getById(item.getId()).getJson();
    itemWithoutBarcode.remove("barcode");
    itemsClient.replace(item.getId(), itemWithoutBarcode);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    JsonObject block = waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1)).get(0);
    assertThat(block.getString("staffInformation"),
      is("Reminder fee sequence 1: The Long Way to a Small, Angry Planet"));
  }

  @Test
  void willFailReminderBeforeChargingWhenBlockTemplateDoesNotExist() {
    final String loanId = checkOutWithPolicy(UUID.randomUUID(), null, null);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    assertErrorPublished(loanId, "manual block template record with ID");
    verifyNumberOfScheduledNotices(0);
    verifyNumberOfSentNotices(0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willFailReminderBeforeChargingWhenBlockTemplateCannotBeFetched() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    FakeStorageModule.addRequestMapping(GET,
      "/manual-block-templates/" + borrowingBlockTemplateId, HTTP_INTERNAL_SERVER_ERROR);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    assertErrorPublished(loanId,
      "/manual-block-templates/" + borrowingBlockTemplateId, "status code: 500");
    verifyNumberOfScheduledNotices(0);
    verifyNumberOfSentNotices(0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willPublishErrorWhenBlockCannotBeCreated() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    FakeStorageModule.addRequestMapping(POST, "/manualblocks", HTTP_INTERNAL_SERVER_ERROR);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    // Like any other failure after the fee was charged today, the fee stays and the reminder is
    // deleted; retrying it is out of scope (separate retry ticket)
    assertErrorPublished(loanId, "/manualblocks", "status code: 500");
    verifyNumberOfScheduledNotices(0);
    verifyNumberOfSentNotices(0);
    assertThat(reminderFees(), hasSize(1));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willNotCreateBlockWhenItemWasDeclaredLost() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    declareLostFixtures.declareItemLost(new DeclareItemLostRequestBuilder()
      .withServicePointId(servicePointsFixture.cd1().getId())
      .forLoanId(UUID.fromString(loanId)));

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    verifyNumberOfSentNotices(0);
    verifyNumberOfScheduledNotices(0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willNotCreateBlockWhenLoanWasClosed() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    final ZonedDateTime runTime = firstReminderRunTime(loanId);
    checkInFixture.checkInByBarcode(item);

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(runTime);

    verifyNumberOfSentNotices(0);
    verifyNumberOfScheduledNotices(0);
    verifyNumberOfPublishedEvents(NOTICE_ERROR, 0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willNotCreateBlockWhenItemWasClaimedReturned() {
    final String loanId = checkOutWithPolicy(borrowingBlockTemplateId, null, null);
    claimItemReturnedFixture.claimItemReturned(UUID.fromString(loanId));

    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    verifyNumberOfSentNotices(0);
    verifyNumberOfScheduledNotices(0);
    verifyNumberOfPublishedEvents(NOTICE_ERROR, 0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  @Test
  void willUseFallbackDescriptionWhenTemplateHasNoTextAtAll() {
    final UUID templateId = createBlockTemplate(" ", null, null,
      new JsonObject().put("borrowing", true));

    final String loanId = checkOutWithPolicy(templateId, null, null);
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      firstReminderRunTime(loanId));

    JsonObject block = waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1)).get(0);
    assertThat(block.getString("desc"), is("Blocked because of reminder fees"));
  }

  @Test
  void willNotCreateBlockOnClosedDay() {
    checkOutDueOnClosedDay(borrowingBlockTemplateId);

    // Due on the closed first day: the reminder is kept and nothing is charged or blocked
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      atStartOfDay(FIRST_DAY, UTC).plusHours(23));

    verifyNumberOfScheduledNotices(1);
    verifyNumberOfSentNotices(0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));

    // Next, open day
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      atStartOfDay(FIRST_DAY.plusDays(1), UTC).plusMinutes(1));

    verifyNumberOfSentNotices(1);
    waitAtMost(1, SECONDS).until(this::reminderFees, hasSize(1));
    waitAtMost(1, SECONDS).until(manualBlocksClient::getAll, hasSize(1));
  }

  @Test
  void willKeepReminderOnClosedDayWhenBlockTemplateDoesNotExist() {
    checkOutDueOnClosedDay(UUID.randomUUID());

    // The template is only fetched on open days, so the reminder is skipped and kept
    scheduledNoticeProcessingClient.runScheduledDigitalRemindersProcessing(
      atStartOfDay(FIRST_DAY, UTC).plusHours(23));

    verifyNumberOfScheduledNotices(1);
    verifyNumberOfSentNotices(0);
    verifyNumberOfPublishedEvents(NOTICE_ERROR, 0);
    assertThat(reminderFees(), hasSize(0));
    assertThat(manualBlocksClient.getAll(), hasSize(0));
  }

  private void checkOutDueOnClosedDay(UUID blockTemplateId) {
    final ZonedDateTime loanDate = atStartOfDay(FIRST_DAY.minusDays(1), UTC)
      .plusHours(10).minusWeeks(3);
    mockClockManagerToReturnFixedDateTime(loanDate);

    final IndividualResource policy = overdueFinePolicyClient.create(
      new OverdueFinePolicyWithReminderFeesBuilder(UUID.randomUUID(), "One day, block")
        .withAddedReminderEntry(1, "day", 1.50, "Email",
          overdueFinePoliciesFixture.FIRST_REMINDER_TEMPLATE_ID.toString(),
          blockTemplateId.toString())
        .withCanSendReminderUponClosedDay(true));
    useFallbackPolicies(policy);
    checkOutFixture.checkOutByBarcode(new CheckOutByBarcodeRequestBuilder()
      .forItem(item)
      .to(borrower)
      .on(loanDate)
      .at(CASE_FIRST_DAY_CLOSED_FOLLOWING_OPEN));
    waitAtMost(1, SECONDS).until(scheduledNoticesClient::getAll, hasSize(1));
  }

  private static void assertErrorPublished(String loanId, String... expectedMessageParts) {
    final JsonObject event = verifyNumberOfPublishedEvents(NOTICE_ERROR, 1).get(0);
    final JsonObject payload = new JsonObject(event.getString("eventPayload"))
      .getJsonObject("payload");

    assertThat(payload.getJsonArray("items").getJsonObject(0).getString("loanId"), is(loanId));
    for (String expectedMessagePart : expectedMessageParts) {
      assertThat(payload.getString("errorMessage"), containsString(expectedMessagePart));
    }
  }

  private String checkOutWithPolicy(UUID firstBlockTemplateId, UUID secondBlockTemplateId,
    UUID thirdBlockTemplateId) {

    final IndividualResource policy = overdueFinePolicyClient.create(
      new OverdueFinePolicyWithReminderFeesBuilder(UUID.randomUUID(), "Reminder fees with blocks")
        .withAddedReminderEntry(2, "day", 1.50, "Email",
          overdueFinePoliciesFixture.FIRST_REMINDER_TEMPLATE_ID.toString(),
          asString(firstBlockTemplateId))
        .withAddedReminderEntry(2, "day", 0.00, "Email",
          overdueFinePoliciesFixture.SECOND_REMINDER_TEMPLATE_ID.toString(),
          asString(secondBlockTemplateId))
        .withAddedReminderEntry(2, "day", 2.15, "Email",
          overdueFinePoliciesFixture.THIRD_REMINDER_TEMPLATE_ID.toString(),
          asString(thirdBlockTemplateId))
        .withCanSendReminderUponClosedDay(true));
    useFallbackPolicies(policy);

    final IndividualResource loan = checkOutFixture.checkOutByBarcode(
      new CheckOutByBarcodeRequestBuilder()
        .forItem(item)
        .to(borrower)
        .on(getZonedDateTime())
        .at(servicePointsFixture.cd1()));

    waitAtMost(1, SECONDS).until(scheduledNoticesClient::getAll, hasSize(1));

    return loan.getId().toString();
  }

  private void useFallbackPolicies(IndividualResource overdueFinePolicy) {
    useFallbackPolicies(
      loanPoliciesFixture.canCirculateRolling().getId(),
      requestPoliciesFixture.allowAllRequestPolicy().getId(),
      noticePoliciesFixture.activeNotice().getId(),
      overdueFinePolicy.getId(),
      lostItemFeePoliciesFixture.facultyStandard().getId());
  }

  private ZonedDateTime firstReminderRunTime(String loanId) {
    ZonedDateTime dueDate = DateFormatUtil.parseDateTime(
      loansClient.get(UUID.fromString(loanId)).getJson().getString("dueDate"));

    // The first reminder is due two days after the due date, so it is processed on the day after
    return dueDate.plusDays(3).truncatedTo(DAYS.toChronoUnit()).plusMinutes(1);
  }

  private static ZonedDateTime nextReminderRunTime(ZonedDateTime previousRunTime) {
    return previousRunTime.plusDays(2).truncatedTo(DAYS.toChronoUnit()).plusMinutes(1);
  }

  private UUID createBlockTemplate(String name, String code, String desc,
    JsonObject blockTemplate) {

    UUID id = UUID.randomUUID();
    JsonObject template = new JsonObject()
      .put("id", id.toString())
      .put("name", name);
    if (code != null) {
      template.put("code", code);
    }
    if (desc != null) {
      template.put("desc", desc);
    }
    if (blockTemplate != null) {
      template.put("blockTemplate", blockTemplate);
    }
    manualBlockTemplatesClient.create(template);

    return id;
  }

  private List<JsonObject> reminderFees() {
    return accountsClient.getAll().stream()
      .filter(account -> REMINDER_FEE_TYPE.equals(account.getString("feeFineType")))
      .toList();
  }

  private static String asString(UUID id) {
    return id == null ? null : id.toString();
  }
}
