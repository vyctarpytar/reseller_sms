package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.account_setup.credit.CreditRepository;
import com.spa.smart_gate_springboot.utils.AppTime;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Component
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
public class SchedulingConfig {
    private final MsgMessageQueueArcRepository arcRepository;
    private final SmsDispatchService smsDispatchService;
    private final CreditRepository creditRepository;
    private final CreditResendService creditResendService;

    /**
     * Statuses that mean "the send failed — try again". {@code DeliveryImpossible} is deliberately NOT
     * here: it is Safaricom's final answer for the recipient (phone off past validity, inactive SIM, DND,
     * or a non-Safaricom number) and is never re-sent, least of all through Airtel — the Airtel channel
     * is for Airtel numbers only (see {@code AiretelService.checkIsAirtel}).
     */
    private static final List<String> RETRYABLE_STATUSES =
            List.of("Exception sending", "ERROR", "ERRORR");

    /** Max messages retried per tick. The throughput knob — tune up if a failure spike backs up. */
    @Value("${sms.retry.batch-size:500}")
    private int retryBatchSize;



    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}",
               fixedDelayString = "${sms.retry.interval-ms:5000}")
    public void retryFailedMessages() {
        List<MsgMessageQueueArc> batch = arcRepository.findRetryBatch(
                RETRYABLE_STATUSES, AppTime.today().minusDays(2).atStartOfDay(), AppTime.now(), retryBatchSize);
        if (batch.isEmpty()) return;

        log.info("Retry cron: re-sending {} failed message(s) via Synq", batch.size());
        smsDispatchService.resendBilledBatch(batch); // 1 UPDATE for the whole batch, then sends
    }


    //disable temporarily
//    @Scheduled(fixedRate = 1000 * 60)
    public void resendSentStatusWithinHrs() {
        try {
            PageRequest pageRequest = PageRequest.of(0, 100);
            Page<MsgMessageQueueArc> pagedData = arcRepository.resendSentStatusAfter4hrs(
                    AppTime.now().getHour() - 4, AppTime.today(), pageRequest);
            // In-place re-send (no delete, no re-debit) — same model as retryOne.
            pagedData.getContent().forEach(smsDispatchService::resendBilled);
        } catch (Exception e) {
            log.error(e.getLocalizedMessage());
        }

    }

    // No @PostConstruct run: that resent the whole PENDING_CREDIT backlog one SMS at a time on the main
    // thread, so Tomcat could not bind until it finished (a big top-up held prod's API down for 5+ min on
    // 2026-12-08). Like every cron here it only starts once the app is up — sms.scheduling.startup-delay-ms
    // after boot — and on the scheduler, never on the startup thread.
    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}",
               fixedDelayString = "${sms.credit-resend.interval-ms:60000}")
    public void resendPendingSMSForCreditsLoadedToday() {
        try {
            List<UUID> accountIds = creditRepository.findAccountIdsWithCreditsLoadedToday(AppTime.today());
            if (accountIds.isEmpty())  return;

            log.info("Credit resend cron: processing {} account(s) with credits loaded today", accountIds.size());
            
            for (UUID accId : accountIds) {
                try {
                    creditResendService.resendPendingSMSAccountCredit(accId);
                } catch (Exception e) {
                    log.error("Failed to resend pending SMS for account {}: {}", accId, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Error in credit resend cron: {}", e.getMessage());
        }
    }


}
