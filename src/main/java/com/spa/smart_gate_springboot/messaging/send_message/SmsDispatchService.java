package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.utils.SmsPages;

import com.spa.smart_gate_springboot.account_setup.account.AccountService;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.SafBulkService;
import com.spa.smart_gate_springboot.utils.AppTime;
import com.spa.smart_gate_springboot.utils.UniqueCodeGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.StringJoiner;

/**
 * Single owner of "persist + debit + send an SMS arc". Every path that bills or dispatches a message —
 * the RabbitMQ consumer (first send), the retry cron (resend failed), and the resend-on-credit flows —
 * goes through here, so the billing rules live in exactly one place.
 *
 * <h3>Idempotency</h3>
 * A message carries a stable {@code msgDedupKey} (stamped at publish). {@link #reserveAndDebit} and
 * {@link #persistPending} insert the arc keyed by that column; the unique index makes a redelivery fail
 * the insert with {@link DataIntegrityViolationException}, which callers treat as "already processed,
 * skip" — so a RabbitMQ redelivery can never double-debit or double-send. Insert happens in the SAME
 * transaction as the debit (save-before-debit), so a crash between them can't leave units debited with
 * no record (the old order debited first, then saved — losing units if the save failed).
 *
 * <h3>Reserve-then-send billing</h3>
 * Units are reserved exactly ONCE, at first processing. Retries ({@link #resendBilled}) re-send the
 * same arc without re-debiting; the carrier id ({@code msgCode}) is regenerated per attempt for DLR
 * correlation while the idempotency key stays fixed. The arc is the source of truth and is never
 * deleted — failures persist as rows the retry cron re-drives.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SmsDispatchService {

    private final MsgMessageQueueArcRepository arcRepo;
    private final AccountService accountService;
    private final SafBulkService safBulkService;
    private final PlatformTransactionManager transactionManager;
    /** Field name selects the bean (RabbitMQConfig.creditResendSendExecutor) among the executors. */
    private final ThreadPoolTaskExecutor creditResendSendExecutor;
    private final SendMetadataCache metadataCache;

    public enum Reservation {
        /** Inserted + debited; caller should now dispatch the carrier send. */
        RESERVED,
        /** Inserted but the account couldn't cover it; persisted as PENDING_CREDIT, no debit, no send. */
        NO_CREDIT
    }

    /**
     * First processing of a queued message: insert the arc (keyed by its unique {@code msgDedupKey})
     * and, in the same transaction, debit the account. The carrier send is intentionally NOT done here
     * — it's external I/O and must run outside the DB transaction (caller invokes {@link #dispatchSend}
     * when this returns {@link Reservation#RESERVED}).
     *
     * @throws DataIntegrityViolationException if the dedup key already exists (redelivery) — the whole
     *         transaction rolls back (nothing inserted, nothing debited) and the caller skips the message.
     */
    public Reservation reserveAndDebit(MsgMessageQueueArc arc) {
        DefaultTransactionDefinition def = new DefaultTransactionDefinition();
        def.setName("reserveAndDebitTx");
        def.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        
        TransactionStatus status = transactionManager.getTransaction(def);
        try {
            arcRepo.saveAndFlush(arc); // flush now so a duplicate dedup key surfaces here (rolls back the tx)
            if (accountService.tryDebitAccountMsgBal(arc.getMsgAccId(), arc.getMsgCostId())) {
                arc.setMsgStatus("PENDING_PROCESSING");
                transactionManager.commit(status);
                return Reservation.RESERVED;
            }
            arc.setMsgStatus("PENDING_CREDIT"); // managed entity — flushed on commit; resend-credit picks it up
            transactionManager.commit(status);
            return Reservation.NO_CREDIT;
        } catch (Exception e) {
            transactionManager.rollback(status);
            throw e;
        }
    }

    /**
     * Batch form of {@link #reserveAndDebit} for the send consumer: per account, insert all of its arcs and
     * debit their TOTAL in ONE short transaction — one {@code jsc_accounts} row lock per account per batch
     * instead of one per SMS, which is what serialised a single-account blast. If the account can't cover
     * the whole group, or the group hits a duplicate dedup key, that transaction rolls back and the group
     * falls back to {@link #reserveAndDebit} one message at a time — so partial credit (send what the
     * balance covers, park the rest PENDING_CREDIT) and redelivery dedup behave exactly as before.
     *
     * @return the arcs that were inserted AND debited — the caller sends these. Never throws for a
     *         duplicate; other failures of one account's group are logged and that group is skipped.
     */
    public List<MsgMessageQueueArc> reserveBatch(List<MsgMessageQueueArc> arcs) {
        List<MsgMessageQueueArc> reserved = new ArrayList<>(arcs.size());
        java.util.Map<java.util.UUID, List<MsgMessageQueueArc>> byAccount = new java.util.LinkedHashMap<>();
        for (MsgMessageQueueArc arc : arcs) {
            byAccount.computeIfAbsent(arc.getMsgAccId(), k -> new ArrayList<>()).add(arc);
        }
        for (java.util.Map.Entry<java.util.UUID, List<MsgMessageQueueArc>> e : byAccount.entrySet()) {
            List<MsgMessageQueueArc> group = e.getValue();
            if (group.size() > 1 && reserveGroup(e.getKey(), group)) {
                reserved.addAll(group);
                continue;
            }
            for (MsgMessageQueueArc arc : group) {
                arc.setMsgId(null); // a rolled-back group insert leaves generated ids on the objects
                try {
                    if (reserveAndDebit(arc) == Reservation.RESERVED) {
                        reserved.add(arc);
                    } else {
                        log.info("[SMS] insufficient credit acc={} cost={} — persisted PENDING_CREDIT (dedup {})",
                                arc.getMsgAccId(), arc.getMsgCostId(), arc.getMsgDedupKey());
                    }
                } catch (DataIntegrityViolationException duplicate) {
                    log.info("[SMS] duplicate delivery (dedup {}) — already processed, skipping", arc.getMsgDedupKey());
                } catch (Exception ex) {
                    log.error("[SMS] reserve failed for dedup {} acc {}: {}", arc.getMsgDedupKey(), arc.getMsgAccId(),
                            ex.getMessage(), ex);
                }
            }
        }
        return reserved;
    }

    /** All-or-nothing insert + debit of one account's group. False (rolled back) when it can't all go. */
    private boolean reserveGroup(java.util.UUID accId, List<MsgMessageQueueArc> group) {
        BigDecimal total = BigDecimal.ZERO;
        for (MsgMessageQueueArc arc : group) total = total.add(arc.getMsgCostId());
        final BigDecimal cost = total;
        try {
            return Boolean.TRUE.equals(new TransactionTemplate(transactionManager).execute(s -> {
                arcRepo.saveAll(group);
                arcRepo.flush(); // a duplicate dedup key surfaces here
                if (!accountService.tryDebitAccountMsgBal(accId, cost)) {
                    s.setRollbackOnly();
                    return false;
                }
                group.forEach(a -> a.setMsgStatus("PENDING_PROCESSING"));
                return true;
            }));
        } catch (DataIntegrityViolationException duplicate) {
            return false; // per-message fallback skips the duplicate(s) and reserves the rest
        }
    }

    /**
     * Send already-billed arcs ON THE CALLING THREAD: Safaricom-bound arcs in requests of up to
     * {@code safaricom.max-dataset-size}, Tanzanian (SMPP) and Airtel-routed arcs one by one. Used by the send
     * consumer, whose thread is its own unit of concurrency. Never throws.
     */
    public void dispatchBatchInline(List<MsgMessageQueueArc> arcs) {
        List<MsgMessageQueueArc> safaricom = new ArrayList<>(arcs.size());
        for (MsgMessageQueueArc arc : arcs) {
            if (safBulkService.isSafaricomBatchable(arc)) {
                safaricom.add(arc);
            } else {
                dispatchSend(arc);
            }
        }
        int max = safBulkService.maxDataSetSize();
        for (int i = 0; i < safaricom.size(); i += max) {
            sendSafaricomChunk(List.copyOf(safaricom.subList(i, Math.min(i + max, safaricom.size()))));
        }
    }

    /**
     * Re-send an arc that was ALREADY billed on its first attempt (the retry-cron path). No re-debit —
     * units stay reserved. A fresh {@code msgCode} is minted so the new attempt's DLRs correlate to it,
     * and {@code msgSentRetried} is set so the cron retries each message at most once.
     */
    public void resendBilled(MsgMessageQueueArc arc) {
        resendBilledBatch(List.of(arc));
    }

    /**
     * Batch form of {@link #resendBilled}: stamp the WHOLE batch back to the DB in one statement, then
     * send. Two phases on purpose —
     * <ol>
     *   <li><b>stamp</b> — mint every fresh {@code msgCode} in memory and write all of them, plus the
     *       {@code PENDING_PROCESSING} status and the {@code msgSentRetried} flag, with a single
     *       {@link MsgMessageQueueArcRepository#markResendDispatching} UPDATE;</li>
     *   <li><b>send</b> — walk the batch doing carrier I/O only, with no DB write of our own.</li>
     * </ol>
     * The old shape interleaved them (save → send → save → send …), so every message paid a detached
     * {@code merge()} — SELECT + UPDATE + commit — mid-loop, and the DB cost of a tick scaled with the
     * batch size. Stamping first also keeps the "at most one retry" guarantee stronger than before: the
     * flag is durable for the entire batch before any send can throw.
     */
    public void resendBilledBatch(List<MsgMessageQueueArc> arcs) {
        if (arcs == null || arcs.isEmpty()) return;

        stampForResend(arcs);
        // Batched + parallel (Safaricom requests of up to safaricom.max-dataset-size, run on the bounded
        // creditResendSendExecutor): a 500-row tick used to go out one carrier call at a time on the
        // scheduler thread (~2 msg/s), so an outage backlog took hours to clear. Never throws.
        dispatchBatch(arcs);
    }

    /** Most attempts the retry cron makes per message before giving up (see markResendDispatching). */
    @org.springframework.beans.factory.annotation.Value("${sms.retry.max-attempts:5}")
    private int maxRetryAttempts;

    /** Phase 1 of {@link #resendBilledBatch}: fresh msgCodes in memory, one UPDATE for the lot. */
    private void stampForResend(List<MsgMessageQueueArc> arcs) {
        UniqueCodeGenerator codeGenerator = new UniqueCodeGenerator();
        StringJoiner ids = new StringJoiner(",");
        StringJoiner codes = new StringJoiner(",");

        for (MsgMessageQueueArc arc : arcs) {
            String msgCode = codeGenerator.generateSecureApiKey();
            arc.setMsgCode(msgCode); // in-memory too: the send reads it as the carrier's uniqueId
            arc.setMsgStatus("PENDING_PROCESSING");
            arc.setMsgSentRetried(true);
            ids.add(arc.getMsgId().toString());
            codes.add(msgCode);
        }

        arcRepo.markResendDispatching(ids.toString(), codes.toString(), AppTime.now(), Math.max(1, maxRetryAttempts));
    }

    /**
     * Resend an arc that was persisted but never billed (PENDING_CREDIT / RS_CREDIT_ISSUE), used when an
     * account/reseller tops up. Debits the existing arc in place and, if funded, sends it. No new row,
     * no delete.
     */
    public CreditResend debitAndResend(MsgMessageQueueArc arc) {
        CreditResend outcome = debitForResend(arc);
        if (outcome == CreditResend.SENT) {
            dispatchSend(arc);
        }
        return outcome;
    }

    /**
     * The billing half of {@link #debitAndResend}: debit the PENDING_CREDIT arc and stamp it
     * PENDING_PROCESSING with a fresh msgCode, but do NOT send. {@code SENT} here means "funded and ready
     * to send" — the credit-resend batcher then publishes it to the batch queue. Once this returns
     * {@code SENT} the units are spent, so the caller must either send the arc or mark it ERROR (the retry
     * cron re-sends ERROR arcs without debiting again).
     */
    public CreditResend debitForResend(MsgMessageQueueArc arc) {
        if (arc.getMsgCostId() == null && !fillMissingCost(arc)) {
            return CreditResend.SKIPPED;
        }
        // Debit + stamp commit together in one SHORT transaction (a crash between them can't leave the
        // units debited with the arc still PENDING_CREDIT, to be debited again by the next top-up), and
        // the commit releases the jsc_accounts row lock before any carrier I/O. Holding it across sends
        // blocks every consumer debiting the same account. Callers must not wrap this in an outer
        // transaction, or REQUIRED joins it and the lock is held until that one ends.
        Boolean funded = new TransactionTemplate(transactionManager).execute(s -> {
            if (!accountService.tryDebitAccountMsgBal(arc.getMsgAccId(), arc.getMsgCostId())) {
                return false;
            }
            arc.setMsgCode(new UniqueCodeGenerator().generateSecureApiKey());
            arc.setMsgStatus("PENDING_PROCESSING");
            arcRepo.save(arc);
            return true;
        });
        return Boolean.TRUE.equals(funded) ? CreditResend.SENT : CreditResend.NO_CREDIT;
    }

    /**
     * Send several already-billed arcs IN PARALLEL on {@code creditResendSendExecutor}: arcs bound for
     * Safaricom are grouped into requests of up to {@code safaricom.max-dataset-size}, each request one
     * task; Tanzanian (SMPP) and Airtel-routed arcs are one task each via {@link #dispatchSend}. Returns
     * when every task has finished, so the consumer acks only after the batch went out. Never throws — a
     * failed Safaricom request marks its arcs ERROR for the retry cron, same as {@link #dispatchSend}.
     */
    public void dispatchBatch(List<MsgMessageQueueArc> arcs) {
        List<MsgMessageQueueArc> safaricom = new ArrayList<>(arcs.size());
        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        for (MsgMessageQueueArc arc : arcs) {
            if (safBulkService.isSafaricomBatchable(arc)) {
                safaricom.add(arc);
            } else {
                tasks.add(CompletableFuture.runAsync(() -> dispatchSend(arc), creditResendSendExecutor));
            }
        }
        int max = safBulkService.maxDataSetSize();
        for (int i = 0; i < safaricom.size(); i += max) {
            List<MsgMessageQueueArc> chunk = List.copyOf(safaricom.subList(i, Math.min(i + max, safaricom.size())));
            tasks.add(CompletableFuture.runAsync(() -> sendSafaricomChunk(chunk), creditResendSendExecutor));
        }
        CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).join();
    }

    private void sendSafaricomChunk(List<MsgMessageQueueArc> chunk) {
        try {
            safBulkService.sendSafaricomBatch(chunk);
        } catch (Exception e) {
            List<String> codes = chunk.stream().map(MsgMessageQueueArc::getMsgCode).toList();
            log.error("[SMS] carrier batch send threw for {} message(s), first msgCode {} (acc {})",
                    codes.size(), codes.get(0), chunk.get(0).getMsgAccId(), e);
            arcRepo.updateInitialReceiveNote("ERROR", 0, codes, sendExceptionReason(e));
        }
    }

    /**
     * Some paths park PENDING_CREDIT arcs without a cost (QueueMsgService's web single sends). Price them
     * now, the same way the first send would (MQReceiverSynq: SmsPages — pages of 150 chars × the account's SMS
     * price, 1.50 when unset); the debit transaction then saves cost and pages onto the arc. Without this
     * the arc was skipped on every top-up — never billed, never sent — and a batch of them at the head of
     * the queue stopped the resend for everything behind it. False only if the arc can't be priced.
     */
    private boolean fillMissingCost(MsgMessageQueueArc arc) {
        try {
            String text = arc.getMsgMessage();
            if (text == null || text.isEmpty()) {
                log.error("[SMS] PENDING_CREDIT arc {} has no cost and no message — skipping resend", arc.getMsgId());
                return false;
            }
            int pages = SmsPages.of(text);
            BigDecimal price = metadataCache.account(arc.getMsgAccId()).smsPrice();
            if (price == null) price = new BigDecimal("1.50");
            arc.setMsgPage(pages);
            arc.setMsgCostId(price.multiply(BigDecimal.valueOf(pages)));
            log.info("[SMS] PENDING_CREDIT arc {} had no cost — priced at {} ({} page(s))",
                    arc.getMsgId(), arc.getMsgCostId(), pages);
            return true;
        } catch (Exception e) {
            log.error("[SMS] PENDING_CREDIT arc {} has no cost and could not be priced — skipping resend: {}",
                    arc.getMsgId(), e.getMessage());
            return false;
        }
    }

    /** Outcome of {@link #debitAndResend}, so the top-up loop knows when to stop. */
    public enum CreditResend {
        /** Debited and handed to the carrier; the arc left PENDING_CREDIT. */
        SENT,
        /** The account still can't cover it; the arc stays PENDING_CREDIT. */
        NO_CREDIT,
        /** Not resendable (no cost and can't be priced); stays PENDING_CREDIT for inspection. */
        SKIPPED
    }

    /**
     * Perform the carrier send for an already-persisted, already-billed arc. The send path records its
     * own HTTP-level outcome (SENT / ERROR) in the DB; this only guards the transport-level throw
     * (timeout, token failure) by marking the arc ERROR so the retry cron re-drives it. Never throws —
     * a send failure must not abort the caller (consumer ack / cron batch loop).
     *
     * <p>The reason is kept in two places: the full stack trace in the log, and
     * {@code SEND_EXCEPTION: <type>: <message>} in {@code msg_status_desc} (a {@code text} column), so the
     * cause is visible from the DB/portal without grepping the log.
     */
    public void dispatchSend(MsgMessageQueueArc arc) {
        try {
            safBulkService.sendArcSms(arc);
        } catch (Exception e) {
            log.error("[SMS] carrier send threw for msgCode {} (dedup {}, sender {}, acc {})",
                    arc.getMsgCode(), arc.getMsgDedupKey(), arc.getMsgSenderIdName(), arc.getMsgAccId(), e);
            arcRepo.updateInitialReceiveNote("ERROR", 0, List.of(arc.getMsgCode()), sendExceptionReason(e));
        }
    }

    /** {@code SEND_EXCEPTION: SocketTimeoutException: timeout} — the type too, since some messages are null. */
    static String sendExceptionReason(Exception e) {
        String message = e.getMessage();
        return "SEND_EXCEPTION: " + e.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message.strip());
    }
}
