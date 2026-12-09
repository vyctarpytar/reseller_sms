package com.spa.smart_gate_springboot.messaging.send_message;

import jakarta.transaction.Transactional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.*;

@Repository
public interface MsgMessageQueueArcRepository extends JpaRepository<MsgMessageQueueArc, UUID> {


    @Query(value = """
             SELECT * FROM msg.message_queue_arc
             WHERE 1=1 and (case when   cast(:msgAccId as UUID) is not null then  msg_acc_id =  cast(:msgAccId as UUID)  else 1=1 end )
                   AND (case when cast ( :msgGrpId as UUID) IS not NULL then   msg_group_id = cast ( :msgGrpId as UUID)  else 1=1 end)
             AND ( case when   cast ( :msgCreatedDate as DATE)   is not null then (msg_created_date >= cast(:msgCreatedDate as date) and msg_created_date < cast(:msgCreatedDate as date) + 1) else 1=1 end )
             AND ( case when   cast ( :msgDateFrom as DATE)   is not null and  cast ( :msgDateTo as DATE)   is not null  
                             then (msg_created_date >= cast(:msgDateFrom as date) and msg_created_date < cast(:msgDateTo as date) + 1)  else 1=1 end )
            AND (case when :msgStatus IS not  NULL then  msg_status = :msgStatus else 1=1 end )
            AND ( cast(:msgStatusCsv as text) IS NULL OR msg_status = ANY(string_to_array(:msgStatusCsv, ',')) )
            AND (case when :msgMessage IS not  NULL then  msg_message ilike :msgMessage else 1=1 end )
            AND (case when :msgSubmobileNo IS not  NULL then  msg_sub_mobile_no ilike :msgSubmobileNo else 1=1 end )
                AND (case when :msgSenderName IS not  NULL then   coalesce(msg_sender_id_name,'-1') = :msgSenderName else 1=1 end )
              and (case when cast(:msgResellerId as uuid) is not null then
                  exists(select 1 from js_core.reseller where  msg_reseller_id = rs_id and ( rs_id =:msgResellerId or rs_created_by =:msgResellerId )) else 1=1 end )
            """, nativeQuery = true)
    Page<MsgMessageQueueArc> findByMessagesArcFilters(@Param("msgAccId") UUID msgAccId, @Param("msgResellerId") UUID msgResellerId, @Param("msgGrpId") UUID msgGrpId,
                                                      @Param("msgCreatedDate") Date msgCreatedDate,
                                                      @Param("msgStatus") String msgStatus, @Param("msgStatusCsv") String msgStatusCsv, @Param("msgSubmobileNo") String msgSubmobileNo, @Param("msgMessage") String msgMessage,
                                                      @Param("msgSenderName") String msgSenderName,
                                                      @Param("msgDateFrom") Date msgDateFrom,
                                                      @Param("msgDateTo") Date msgDateTo,
                                                      Pageable pageable);


    @Query(value = """
            SELECT DISTINCT m.msg_status FROM msg.message_queue_arc m 
            where
                 1= 1 
                 and case when cast( :msgAccId as UUID) is not null then   msg_acc_id = cast(:msgAccId as UUID) else 1=1 end
                 and case when cast( :perReseller as UUID) is not null then   
                     exists(select 1 from js_core.jsc_accounts where acc_id = msg_acc_id and acc_reseller_id =  cast(:perReseller as UUID) )
                     else 1=1 end
            """, nativeQuery = true)
    List<String> findDistinctMsgStatus(@Param("msgAccId") UUID msgAccId, @Param("perReseller") UUID perReseller);


    @Query(value = """
            SELECT  TO_CHAR(msg_created_date, 'HH24:MI') as  msg_created_date,msg_status, cast( count(*) as int ) as msg_count
                        FROM msg.message_queue_arc
                        WHERE 1=1 and (case when cast(:msgAccId as UUID) is not null then  msg_acc_id = :msgAccId else 1=1 end )
            
                          and  (msg_created_date >= coalesce(cast(:msgCreatedFromDate as date), cast(:msgCreatedDate as date))
                 and msg_created_date < (case when cast(:msgCreatedFromDate as date) is not null then cast(:msgCreatedToDate as date) else cast(:msgCreatedDate as date) end) + 1)
                        AND (case when :msgStatus IS NOT  NULL then  msg_status = :msgStatus else 1=1 end )
                         and (case when cast(:msgSalesUserId as UUID) is not null then
                             exists(select 1 from js_core.jsc_accounts where acc_created_by = :msgSalesUserId and msg_acc_id = acc_id) else 1=1 end )
                        and (case when cast(:msgResellerId as uuid) is not null then
                            exists(select  1 from js_core.jsc_accounts where msg_acc_id = acc_id and acc_reseller_id = :msgResellerId) else 1=1 end )
                          AND (case when :msgSenderName IS not  NULL then   coalesce(msg_sender_id_name,'-1') = :msgSenderName else 1=1 end )
                        GROUP BY  TO_CHAR(msg_created_date, 'HH24:MI'),msg_status order by msg_created_date asc
            """, nativeQuery = true)
    List<Object[]> getTimeSeriesDataForToday(@Param("msgAccId") UUID msgAccId, @Param("msgCreatedDate") Date msgCreatedDate, @Param("msgStatus") String msgStatus, @Param("msgSalesUserId") UUID msgSalesUserId, @Param("msgResellerId") UUID msgResellerId, @Param("msgSenderName") String msgSenderName, @Param("msgCreatedFromDate") Date msgCreatedFromDate, @Param("msgCreatedToDate") Date msgCreatedToDate);

    @Query(value = """
            SELECT  msg_status,cast( count(*) as int ) as msg_count
                        FROM msg.message_queue_arc
                         WHERE 1=1 and (case when  cast(:msgAccId as UUID) is not null then  msg_acc_id = :msgAccId else 1=1 end )
                            and  (msg_created_date >= coalesce(cast(:msgCreatedFromDate as date), cast(:msgCreatedDate as date))
                 and msg_created_date < (case when cast(:msgCreatedFromDate as date) is not null then cast(:msgCreatedToDate as date) else cast(:msgCreatedDate as date) end) + 1)
                        AND (case when :msgStatus IS NOT  NULL then  msg_status = :msgStatus else 1=1 end )
                         and (case when cast(:msgSalesUserId as UUID) is not null then
                             exists(select 1 from js_core.jsc_accounts where acc_created_by = :msgSalesUserId and msg_acc_id = acc_id) else 1=1 end )
                          and (case when cast(:msgResellerId as uuid) is not null then
                            exists(select  1 from js_core.jsc_accounts where msg_acc_id = acc_id and acc_reseller_id = :msgResellerId) else 1=1 end )
                           AND (case when :msgSenderName IS not  NULL then   coalesce(msg_sender_id_name,'-1') = :msgSenderName else 1=1 end )
                        GROUP BY msg_status
            """, nativeQuery = true)
    List<Object[]> getMessageStatusStatForToday(@Param("msgAccId") UUID msgAccId, @Param("msgCreatedDate") Date msgCreatedDate, @Param("msgStatus") String msgStatus, @Param("msgSalesUserId") UUID msgSalesUserId, @Param("msgResellerId") UUID msgResellerId, @Param("msgSenderName") String msgSenderName, @Param("msgCreatedFromDate") Date msgCreatedFromDate, @Param("msgCreatedToDate") Date msgCreatedToDate);


    /**
     * Messages that have a client callback URL and a delivery report received
     * (msg_delivered_date set), but whose delivery report has not yet been pushed
     * to the client server (msg_client_delivery_status still 'PENDING').
     * A row is only returned if it has never been attempted, or its last attempt
     * was before {@code retryBefore} (i.e. older than the retry interval).
     * Used by the {@code ClientDeliveryResponses} cron.
     */
    @Query(value = """
            SELECT * FROM msg.message_queue_arc
            WHERE msg_callback_url IS NOT NULL
              AND msg_client_delivery_status = 'PENDING'
              AND msg_delivered_date IS NOT NULL
              AND msg_created_date >= cast(:createdOnOrAfter as date)
              AND (msg_last_callback_attempt IS NULL OR msg_last_callback_attempt <= :retryBefore)
            ORDER BY msg_last_callback_attempt ASC NULLS FIRST
            """, nativeQuery = true)
    Page<MsgMessageQueueArc> findPendingClientCallbacks(@Param("retryBefore") java.time.LocalDateTime retryBefore,
                                                        @Param("createdOnOrAfter") java.time.LocalDate createdOnOrAfter,
                                                        Pageable pageable);


    /**
     * Messages that have a client callback URL but were never sent / never received a
     * delivery report (msg_delivered_date IS NULL) and are stuck in a non-deliverable
     * status (e.g. PENDING_CREDIT, RS_CREDIT_ISSUE). Only messages older than
     * {@code stuckBefore} (a grace period) are returned, so transient queue states are
     * not reported as failures. Same per-row retry back-off as the delivery callback.
     * Used by the {@code ClientDeliveryResponses} cron.
     */
    @Query(value = """
            SELECT * FROM msg.message_queue_arc
            WHERE msg_callback_url IS NOT NULL
              AND msg_client_delivery_status = 'PENDING'
              AND msg_delivered_date IS NULL
              AND msg_status IN (:statuses)
              AND msg_created_date <= :stuckBefore
              AND msg_created_date >= cast(:createdOnOrAfter as date)
              AND (msg_last_callback_attempt IS NULL OR msg_last_callback_attempt <= :retryBefore)
            ORDER BY msg_last_callback_attempt ASC NULLS FIRST
            """, nativeQuery = true)
    Page<MsgMessageQueueArc> findStuckClientCallbacks(@Param("statuses") List<String> statuses,
                                                      @Param("stuckBefore") java.time.LocalDateTime stuckBefore,
                                                      @Param("retryBefore") java.time.LocalDateTime retryBefore,
                                                      @Param("createdOnOrAfter") java.time.LocalDate createdOnOrAfter,
                                                      Pageable pageable);

    @Query(value = """
            SELECT * FROM msg.message_queue_arc m WHERE cast(m.msg_acc_id as UUID) = cast( :accountId as UUID)
                        AND m.msg_status = :msgStatus
                        AND cast(m.msg_created_date as date) > :createdAfter
            """, nativeQuery = true)
    List<MsgMessageQueueArc> getMsgPendingCreditForAccount(@Param("accountId") UUID accountId,
                                                           @Param("msgStatus") String msgStatus,
                                                           @Param("createdAfter") java.time.LocalDate createdAfter);

    /**
     * The oldest {@code :limit} credit-pending arcs of an account — the top-up resend's work list.
     * Always read from the head (no offset): every row the resend funds leaves {@code :msgStatus}, so
     * the next call returns the next rows. Offset paging over this set skipped a page of 500 for every
     * page it sent. Oldest first, so a partial top-up funds the queue in arrival order.
     *
     * <p>Excludes the low-balance alerts ({@code msg_created_by_email = 'AUTO'}, LowBalanceAlertCron):
     * parked for want of credit, they would otherwise go out right after the top-up that made them
     * false ("your balance is low (0.00)") — one per throttle window the account sat empty. Rows with no
     * text are excluded too: they can't be priced or sent, and left at the head they'd stop the resend.
     */
    @Query(value = """
            SELECT * FROM msg.message_queue_arc m
            WHERE  m.msg_acc_id = :accountId
              AND  m.msg_status = :msgStatus
              AND  cast(m.msg_created_date as date) > :createdAfter
              AND  m.msg_created_by_email IS DISTINCT FROM 'AUTO'
              AND  coalesce(m.msg_message, '') <> ''
            ORDER BY m.msg_created_date, m.msg_id
            LIMIT  :limit
            """, nativeQuery = true)
    List<MsgMessageQueueArc> findOldestPendingCredit(@Param("accountId") UUID accountId,
                                                     @Param("msgStatus") String msgStatus,
                                                     @Param("createdAfter") java.time.LocalDate createdAfter,
                                                     @Param("limit") int limit);





    /**
     * Next batch of failed sends to retry — across ALL tenants in ONE indexed query, oldest first,
     * bounded by {@code :limit}. Replaces the old per-reseller {@code resendSmsPagable}, which the
     * cron called once per (reseller × status) every few seconds, each call first loading the
     * reseller's accounts and then passing them as a giant {@code IN (...)} list — so its cost grew
     * with tenant count.
     * <p>
     * {@code msg_sent_retried IS NOT TRUE} skips rows the cron has given up on, and is written in exactly
     * the shape of the partial index {@code idx_mqa_retry} so Postgres can use it (the old
     * {@code coalesce(msg_sent_retried, true) = false} could not, so every tick scanned the table — and it
     * also silently skipped rows whose flag was NULL, leaving them billed and never re-sent).
     * {@code msg_next_retry_at} is the backoff gate set by {@link #markResendDispatching}.
     * <p>
     * <b>OTPs are never retried.</b> A one-time code is only useful for the few seconds around the
     * user's login attempt; re-sending it minutes later just delivers a stale (often already-expired,
     * already-superseded) code and reads as a duplicate/suspicious SMS to the recipient. The exclusion
     * is done in SQL, not in the cron loop, so skipped OTPs don't eat slots out of {@code :limit}.
     * The word-boundary regex ({@code \\yotp\\y}, case-insensitive) matches the standalone word only —
     * it won't swallow a legitimate message containing "otp" inside another word (footpath, hotplate).
     */
    @Query(value = """
            SELECT * FROM msg.message_queue_arc
            WHERE msg_status IN (:statuses)
              AND msg_sent_retried IS NOT TRUE
              AND msg_created_date >= :createdOnOrAfter
              AND (msg_next_retry_at IS NULL OR msg_next_retry_at <= :now)
              AND coalesce(msg_message, '') !~* '\\yotp\\y'
            ORDER BY msg_created_date
            LIMIT :limit
            """, nativeQuery = true)
    List<MsgMessageQueueArc> findRetryBatch(@Param("statuses") List<String> statuses,
                                            @Param("createdOnOrAfter") java.time.LocalDateTime createdOnOrAfter,
                                            @Param("now") java.time.LocalDateTime now,
                                            @Param("limit") int limit);


    /**
     * Claim a whole re-send batch in ONE statement: stamp each row with its freshly minted
     * {@code msg_code}, flip it back to {@code PENDING_PROCESSING}, count the attempt, and set the backoff
     * for the NEXT one should this send fail too (1 min, 5 min, 15 min, then 60 min). After
     * {@code :maxAttempts} attempts the row is marked retried, i.e. given up — so a carrier outage gets
     * ~80 minutes of retries instead of one retry 5 seconds later, straight into the same outage.
     * <p>
     * Replaces the per-message {@code save()} the retry cron used to do inside its send loop. Those
     * entities are <b>detached</b> (the cron isn't transactional, so each repository call gets its own
     * EntityManager), which made every {@code save()} a {@code merge()} — a SELECT + an UPDATE + a
     * commit, per message. A 500-row tick therefore cost ~1500 round-trips before a single SMS left the
     * box; now it costs one.
     * <p>
     * {@code ids} and {@code codes} are positionally-paired CSV lists — same length, same order — zipped
     * back into rows by Postgres' two-argument {@code unnest}, so no SQL is string-built in Java.
     * msgCodes are URL-safe Base64 ({@code UniqueCodeGenerator}), so they can never contain a comma.
     */
    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
                UPDATE msg.message_queue_arc a
                SET msg_code = v.code,
                    msg_status = 'PENDING_PROCESSING',
                    msg_send_attempts = coalesce(a.msg_send_attempts, 0) + 1,
                    msg_sent_retried = (coalesce(a.msg_send_attempts, 0) + 1 >= :maxAttempts),
                    msg_next_retry_at = cast(:now as timestamp) + CASE coalesce(a.msg_send_attempts, 0) + 1
                            WHEN 1 THEN interval '1 minute'
                            WHEN 2 THEN interval '5 minutes'
                            WHEN 3 THEN interval '15 minutes'
                            ELSE interval '60 minutes' END
                FROM unnest(cast(string_to_array(:ids, ',') as uuid[]),
                            string_to_array(:codes, ',')) AS v(id, code)
                WHERE a.msg_id = v.id
            """)
    int markResendDispatching(@Param("ids") String ids, @Param("codes") String codes,
                              @Param("now") java.time.LocalDateTime now, @Param("maxAttempts") int maxAttempts);


    /**
     * Flag a batch of messages as retried in ONE statement — the Airtel-fallback half of the retry cron,
     * which keeps its existing {@code msg_code} (Airtel mints its own on response) and so only needs the
     * flag. Set <em>before</em> the sends, so a message can't loop if its send blows up.
     */
    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
                UPDATE msg.message_queue_arc
                SET msg_sent_retried = true
                WHERE msg_id = ANY (cast(string_to_array(:ids, ',') as uuid[]))
            """)
    int markSentRetried(@Param("ids") String ids);


    @Query(value = """
            select   * from msg.message_queue_arc
            where msg_status = 'SENT'
             and cast(extract(hour from msg_created_date) as integer) <= :maxCreatedHour
            and (msg_created_date >= cast(:today as date) and msg_created_date < cast(:today as date) + 1)
            and msg_error_desc ilike '%Request processed successfully%'
            and COALESCE(msg_sent_retried,FALSE) = false
            """, nativeQuery = true)
    Page<MsgMessageQueueArc> resendSentStatusAfter4hrs(@Param("maxCreatedHour") int maxCreatedHour,
                                                       @Param("today") java.time.LocalDate today,
                                                       Pageable pageable);



    List<MsgMessageQueueArc> findByMsgCode(String msgCode);




    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
                UPDATE msg.message_queue_arc
                SET msg_client_delivery_status = 'NOTIFIED',
                    msg_retry_count = 0,
                    msg_last_callback_attempt = :attemptTime
                WHERE msg_id = :msgId
            """)
    void markClientCallbackNotified(@Param("msgId") UUID msgId, @Param("attemptTime") java.time.LocalDateTime attemptTime);


    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
                UPDATE msg.message_queue_arc
                SET msg_retry_count = :counter,
                    msg_last_callback_attempt = :attemptTime
                WHERE msg_id = :msgId
            """)
    void updateClientCallbackRetry(@Param("msgId") UUID msgId, @Param("counter") int counter, @Param("attemptTime") java.time.LocalDateTime attemptTime);


    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
                UPDATE msg.message_queue_arc
                SET msg_client_delivery_status = 'CALLBACK_FAILED',
                    msg_retry_count = :counter,
                    msg_last_callback_attempt = :attemptTime
                WHERE msg_id = :msgId
            """)
    void markClientCallbackFailed(@Param("msgId") UUID msgId, @Param("counter") int counter, @Param("attemptTime") java.time.LocalDateTime attemptTime);


    /**
     * Record the hand-off of an arc to the SMPP gateway (a Tanzanian recipient — see
     * {@code SmppRouteService}). {@code msg_sender_level = 'SMPP'} marks the channel, like 'SWITCHPORT'
     * does for the Airtel gateway; the carrier DLR is written onto this row later by the gateway itself.
     */
    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
              update msg.message_queue_arc
              set msg_status = :msgStatus,
                  msg_status_desc = :msgResponse,
                  msg_sender_level = 'SMPP'
              where msg_code = :msgCode
                and msg_status = 'PENDING_PROCESSING'
            """)
    int markSmppDispatch(@Param("msgCode") String msgCode, @Param("msgStatus") String msgStatus,
                         @Param("msgResponse") String msgResponse);

    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
              update msg.message_queue_arc
              set msg_status = :msgStatus,
              msg_status_code = :msgStatusCode,
                          msg_Status_desc = :msgResponse
              where msg_code in (:msgCode)
                          and msg_status = 'PENDING_PROCESSING'
            """)
    void updateInitialReceiveNote(@Param("msgStatus") String msgStatus, @Param("msgStatusCode") int msgStatusCode, @Param("msgCode") List<String> msgCode, @Param("msgResponse") String msgResponse);


    /**
     * A message whose number can never be sent: ERROR with the reason, and {@code msg_sent_retried = true}
     * so the retry cron's {@code IS NOT TRUE} filter never picks it up again.
     */
    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
              update msg.message_queue_arc
              set msg_status = 'ERROR',
                  msg_status_code = 0,
                  msg_Status_desc = :reason,
                  msg_sent_retried = true
              where msg_code = :msgCode
                          and msg_status = 'PENDING_PROCESSING'
            """)
    void markInvalidNumber(@Param("msgCode") String msgCode, @Param("reason") String reason);

    /** The {@code smpp:…} dedup key(s) of the arc row a DLR just updated — empty for non-SMPP sends. */
    @Query(nativeQuery = true, value = """
              select msg_dedup_key from msg.message_queue_arc
              where msg_code = :msgCode and msg_sub_mobile_no = :msisdn and msg_dedup_key like 'smpp:%'
            """)
    List<String> findSmppDedupKeys(@Param("msgCode") String msgCode, @Param("msisdn") String msisdn);

    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
              update msg.message_queue_arc
              set msg_status = :msgStatus,
              msg_delivered_date = :deliveredDate,
              msg_Request_Id = :msgRequestId
              where msg_code = :msgCode
              and msg_sub_mobile_no =:msisdn
              and msg_status is distinct from 'DeliveredToTerminal'
            """)
    // A late or replayed DLR (carrier retries, out-of-order delivery under load) must not turn a
    // delivered message back into DeliveryImpossible/expired: delivered is final.
    void updateDeliverNote(@Param("msgStatus") String msgStatus,
                           @Param("msgRequestId") String msgRequestId,
                           @Param("msisdn") String msisdn,
                           @Param("msgCode") String msgCode,
                           @Param("deliveredDate") java.time.LocalDateTime deliveredDate);

    /**
     * Whether Safaricom has ever delivered to this recipient: a {@code DeliveredToTerminal} that did
     * <em>not</em> come through the Airtel gateway (those rows carry {@code msg_sender_level = 'SWITCHPORT'}).
     * A number Safaricom has delivered to is a Safaricom subscriber, so a later {@code DeliveryImpossible}
     * (phone off, inactive SIM, DND) must not mark it as Airtel.
     *
     * <p>Recipients are stored as submitted (0722…, 254722…, +254722…), so callers pass every equivalent
     * form. Served by the partial index {@code idx_mqa_delivered_msisdn} (db/performance_indexes.sql).
     */
    @Query(nativeQuery = true, value = """
            select exists(
                select 1 from msg.message_queue_arc
                where msg_status = 'DeliveredToTerminal'
                  and msg_sender_level is distinct from 'SWITCHPORT'
                  and msg_sub_mobile_no in (:msisdns)
            )
            """)
    boolean existsDeliveredBySafaricom(@Param("msisdns") Collection<String> msisdns);

}


