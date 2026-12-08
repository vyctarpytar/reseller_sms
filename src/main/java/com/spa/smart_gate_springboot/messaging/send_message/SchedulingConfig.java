package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.account_setup.credit.CreditRepository;
import com.spa.smart_gate_springboot.utils.AppTime;

import com.spa.smart_gate_springboot.messaging.send_message.airtel.AiretelService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;

@Component
@EnableScheduling
@RequiredArgsConstructor
@Slf4j
public class SchedulingConfig {
    private final MsgMessageQueueArcRepository arcRepository;
    private final AiretelService airetelService;
    private final SmsDispatchService smsDispatchService;
    private final CreditRepository creditRepository;
    private final CreditResendService creditResendService;

    /** Statuses that mean "the send failed — try again". */
    private static final List<String> RETRYABLE_STATUSES =
            List.of("Exception sending", "ERROR", "ERRORR", "DeliveryImpossible");
    /** Safaricom couldn't deliver — this status falls back to Airtel instead of re-queuing to Synq. */
    private static final String DELIVERY_IMPOSSIBLE = "DeliveryImpossible";

    /** Max messages retried per tick. The throughput knob — tune up if a failure spike backs up. */
    @Value("${sms.retry.batch-size:500}")
    private int retryBatchSize;



    @Scheduled(initialDelayString = "${sms.scheduling.startup-delay-ms:60000}",
               fixedDelayString = "${sms.retry.interval-ms:5000}")
    public void retryFailedMessages() {
        List<MsgMessageQueueArc> batch = arcRepository.findRetryBatch(
                RETRYABLE_STATUSES, AppTime.today().minusDays(2).atStartOfDay(), AppTime.now(), retryBatchSize);
        if (batch.isEmpty()) return;

        List<MsgMessageQueueArc> airtelFallback = new ArrayList<>();
        List<MsgMessageQueueArc> resend = new ArrayList<>();
        for (MsgMessageQueueArc m : batch) {
            (DELIVERY_IMPOSSIBLE.equalsIgnoreCase(m.getMsgStatus()) ? airtelFallback : resend).add(m);
        }

        log.info("Retry cron: processing {} failed message(s) — {} via Airtel fallback, {} re-sent via Synq",
                batch.size(), airtelFallback.size(), resend.size());

        markRetried(airtelFallback);                  // 1 UPDATE for the whole Airtel half
        smsDispatchService.resendBilledBatch(resend); // 1 UPDATE for the whole Synq half, then sends
        sendViaAirtel(airtelFallback);
    }

    /** Flag the Airtel half as retried in one statement, and mirror it onto the in-memory arcs. */
    private void markRetried(List<MsgMessageQueueArc> msgs) {
        if (msgs.isEmpty()) return;

        StringJoiner ids = new StringJoiner(",");
        for (MsgMessageQueueArc m : msgs) {
            m.setMsgSentRetried(true);
            ids.add(m.getMsgId().toString());
        }
        arcRepository.markSentRetried(ids.toString());
    }

    /**
     * Carrier I/O only — the retried flag is already persisted by {@link #markRetried}. The Airtel send
     * records its own outcome, so nothing here writes to the DB. (The MSISDN was already recorded as an
     * Airtel number when the DeliveryImpossible DLR arrived — see SafDlrService.)
     */
    private void sendViaAirtel(List<MsgMessageQueueArc> msgs) {
        for (MsgMessageQueueArc m : msgs) {
            try {
                log.info("Saf failed :- Now Sending to Airtel");
                airetelService.sendMessageViaAirTel(m, false); // bill=false: already reserved on the Saf attempt
            } catch (Exception e) {
                log.error("Retry failed for msgCode {} : {}", m.getMsgCode(), e.getMessage());
            }
        }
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
