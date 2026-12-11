package org.folio.circulation.domain.notice.schedule;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.commons.lang3.StringUtils.firstNonBlank;
import static org.apache.commons.lang3.StringUtils.isBlank;

import java.util.UUID;

import org.folio.circulation.domain.Item;
import org.folio.circulation.domain.Loan;
import org.folio.circulation.domain.ManualBlock;
import org.folio.circulation.domain.ManualBlockTemplate;
import org.folio.circulation.domain.policy.RemindersPolicy.ReminderConfig;

/**
 * Builds the manual patron block for a reminder fee sequence that has a block template
 * (reminderSchedule[].blockTemplateId of the reminder fees policy).
 * <p>
 * The block id is derived from the loan id and the sequence number, so processing the same
 * sequence of the same loan again refers to the same block and never creates a second one.
 */
final class ReminderPatronBlock {
  private static final String BLOCK_ID_NAMESPACE = "reminder-patron-block:";
  // The block description is required, but a template may have only a blank name
  static final String FALLBACK_DESCRIPTION = "Blocked because of reminder fees";

  private ReminderPatronBlock() { }

  static ManualBlock build(ManualBlockTemplate template, Loan loan, ReminderConfig reminder) {
    return ManualBlock.builder()
      .id(blockIdFor(loan.getId(), reminder.getSequenceNumber()))
      .userId(loan.getUserId())
      // Only the template name is required, so fall back to it for the required block description
      .desc(firstNonBlank(template.getBlockDesc(), template.getDesc(), template.getName(),
        FALLBACK_DESCRIPTION))
      .code(template.getCode())
      .patronMessage(template.getPatronMessage())
      .staffInformation(staffInformation(loan.getItem(), reminder))
      .borrowing(template.isBorrowing())
      .renewals(template.isRenewals())
      .requests(template.isRequests())
      .build();
  }

  private static String blockIdFor(String loanId, int sequenceNumber) {
    return UUID.nameUUIDFromBytes((BLOCK_ID_NAMESPACE + loanId + ":" + sequenceNumber)
      .getBytes(UTF_8)).toString();
  }

  private static String staffInformation(Item item, ReminderConfig reminder) {
    // Barcodes are optional in FOLIO, so do not print "(null)" for items without one
    final String itemDescription = isBlank(item.getBarcode())
      ? item.getTitle()
      : String.format("%s (%s)", item.getTitle(), item.getBarcode());

    return String.format("Reminder fee sequence %d: %s", reminder.getSequenceNumber(),
      itemDescription);
  }
}
