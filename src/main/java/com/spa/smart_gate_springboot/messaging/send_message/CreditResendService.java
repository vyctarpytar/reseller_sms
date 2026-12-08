package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.MQRes.MQConfig;
import com.spa.smart_gate_springboot.MQRes.RMQPublisher;
import com.spa.smart_gate_springboot.utils.AppTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The top-up resend: funds an account's PENDING_CREDIT arcs and queues them for batched sending.
 *
 * <p><b>Deliberately NOT {@code @Transactional}</b> (it used to live in the class-level-transactional
 * QueueMsgService). Run inside a transaction it held the first debit's row lock on {@code jsc_accounts}
 * until the whole backlog was done, blocking every live send for the account; even under
 * {@code NOT_SUPPORTED} Spring kept one connection bound for the whole loop (Hikari "Apparent connection
 * leak"), and a restart mid-loop rolled back thousands of already-sent messages to PENDING_CREDIT. Here
 * every repository call and every {@link SmsDispatchService#debitForResend} commits on its own.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CreditResendService {

    private final MsgMessageQueueArcRepository arcRepository;
    private final SmsDispatchService smsDispatchService;
    private final RMQPublisher rmqPublisher;

    /**
     * Accounts with a top-up resend running right now. The credit cron (fixedDelay, so never overlapping
     * itself) is the only caller today; the guard stays so a future second caller can't read the same
     * PENDING_CREDIT rows concurrently and debit one twice.
     */
    private final Set<UUID> creditResendInFlight = ConcurrentHashMap.newKeySet();

    public void resendPendingSMSAccountCredit(UUID accId) {
        if (!creditResendInFlight.add(accId)) {
            log.info("Pending-credit resend already running for account {} — skipping this trigger", accId);
            return;
        }
        try {
            resendPendingCredit(accId);
        } finally {
            creditResendInFlight.remove(accId);
        }
    }

    /** Arcs per carrier request on the top-up resend (one RabbitMQ message = one Safaricom request). */
    @Value("${sms.credit-resend.batch-size:100}")
    private int creditResendBatchSize;

    /**
     * In-place top-up resend, batched: read the oldest PENDING_CREDIT arcs a batch at a time, debit each
     * (short per-arc transaction; the arc becomes PENDING_PROCESSING with a fresh msgCode), then publish
     * the funded ids as ONE message to {@link MQConfig#CREDIT_RESEND_BATCH}. {@link CreditResendBatchListener}
     * consumers send each batch in a single carrier request, several batches at once. This loop does only
     * DB work and a publish, so it no longer waits on the carrier per SMS.
     *
     * <p>Always reads from the head — a debited arc leaves PENDING_CREDIT, so the next read returns the
     * next rows. Stops when the account runs out ({@code NO_CREDIT}: the rest stays pending for the next
     * top-up or cron tick) or when a whole batch funds nothing, so it can never spin on the same rows.
     */
    private void resendPendingCredit(UUID accId) {
        final int batchSize = Math.max(1, creditResendBatchSize);
        LocalDate createdAfter = AppTime.today().minusDays(3);
        int queued = 0;
        int batches = 0;
        while (true) {
            List<MsgMessageQueueArc> pending = arcRepository.findOldestPendingCredit(
                    accId, "PENDING_CREDIT", createdAfter, batchSize);
            if (pending.isEmpty()) {
                break;
            }
            List<MsgMessageQueueArc> funded = new ArrayList<>(pending.size());
            boolean outOfCredit = false;
            for (MsgMessageQueueArc arc : pending) {
                SmsDispatchService.CreditResend outcome = smsDispatchService.debitForResend(arc);
                if (outcome == SmsDispatchService.CreditResend.SENT) {
                    funded.add(arc);
                } else if (outcome == SmsDispatchService.CreditResend.NO_CREDIT) {
                    outOfCredit = true;
                    break;
                }
            }
            if (!funded.isEmpty()) {
                publishCreditResendBatch(accId, funded);
                queued += funded.size();
                batches++;
            }
            if (outOfCredit || funded.isEmpty() || pending.size() < batchSize) {
                if (outOfCredit) {
                    log.info("Pending-credit resend for account {}: credit exhausted after {} message(s)", accId, queued);
                }
                break;
            }
        }
        if (queued > 0) {
            log.info("Pending-credit resend for account {}: {} message(s) debited and queued in {} batch(es)",
                    accId, queued, batches);
        }
    }

    /**
     * The units for these arcs are already spent, so if the publish fails they are marked ERROR: the retry
     * cron re-sends ERROR arcs without debiting again. Left PENDING_PROCESSING they would never go out.
     */
    private void publishCreditResendBatch(UUID accId, List<MsgMessageQueueArc> funded) {
        List<UUID> ids = funded.stream().map(MsgMessageQueueArc::getMsgId).toList();
        try {
            rmqPublisher.publishToOutQueue(new CreditResendBatch(accId, ids), MQConfig.CREDIT_RESEND_BATCH);
        } catch (Exception e) {
            log.error("Pending-credit resend for account {}: publishing a batch of {} failed — marking ERROR for the retry cron",
                    accId, ids.size(), e);
            arcRepository.updateInitialReceiveNote("ERROR", 0,
                    funded.stream().map(MsgMessageQueueArc::getMsgCode).toList(),
                    "BATCH_PUBLISH_FAILED: " + e.getClass().getSimpleName());
        }
    }

}
