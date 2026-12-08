package com.spa.smart_gate_springboot.dashboad.reports;

import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArc;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;
import java.util.UUID;

@Repository
public interface ReportRepository extends JpaRepository<MsgMessageQueueArc, UUID> {
    @Query(value = """
            SELECT  msg_sender_id_name,cast( count(*) as int ) as msg_count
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
                        GROUP BY msg_sender_id_name
            """, nativeQuery = true)
    List<Object[]> getSmsSummaryPerAccount(@Param("msgAccId") UUID msgAccId, @Param("msgCreatedDate") Date msgCreatedDate, @Param("msgStatus") String msgStatus, @Param("msgSalesUserId") UUID msgSalesUserId, @Param("msgResellerId") UUID msgResellerId, @Param("msgSenderName") String msgSenderName, @Param("msgCreatedFromDate") Date msgCreatedFromDate, @Param("msgCreatedToDate") Date msgCreatedToDate);


//    daily saummary usage

    /**
     * Reads msg.rpt_daily_status (see DailyStatusSummaryService), not the raw archive: re-aggregating
     * message_queue_arc per click took 18-37s for a month. At most ~2 minutes stale for today.
     */
    @Query(value = """
            SELECT rpt_date, cast(SUM(rpt_pages) as int), cast(SUM(rpt_cost) as numeric)
            FROM msg.rpt_daily_status
            WHERE (cast(:msgAccId as uuid) is null or rpt_acc_id = cast(:msgAccId as uuid))
              and rpt_date >= coalesce(cast(:msgCreatedFromDate as date), cast(:msgCreatedDate as date))
              and rpt_date <= (case when cast(:msgCreatedFromDate as date) is not null
                                    then cast(:msgCreatedToDate as date) else cast(:msgCreatedDate as date) end)
              and (cast(:msgSalesUserId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_created_by = cast(:msgSalesUserId as uuid)))
              and (cast(:msgResellerId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_reseller_id = cast(:msgResellerId as uuid)))
              and rpt_status NOT IN ('PENDING_CREDIT', 'PENDING_ENROUTE', 'PENDING_PROCESSING',
                                     'PROCESSING', 'Processing', 'OUTCRED', 'SENTERR', 'SYSTERR')
            GROUP BY rpt_date
            ORDER BY rpt_date DESC
            """, countQuery = """
            SELECT count(distinct rpt_date) FROM msg.rpt_daily_status
            WHERE (cast(:msgAccId as uuid) is null or rpt_acc_id = cast(:msgAccId as uuid))
              and rpt_date >= coalesce(cast(:msgCreatedFromDate as date), cast(:msgCreatedDate as date))
              and rpt_date <= (case when cast(:msgCreatedFromDate as date) is not null
                                    then cast(:msgCreatedToDate as date) else cast(:msgCreatedDate as date) end)
              and (cast(:msgSalesUserId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_created_by = cast(:msgSalesUserId as uuid)))
              and (cast(:msgResellerId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_reseller_id = cast(:msgResellerId as uuid)))
              and rpt_status NOT IN ('PENDING_CREDIT', 'PENDING_ENROUTE', 'PENDING_PROCESSING',
                                     'PROCESSING', 'Processing', 'OUTCRED', 'SENTERR', 'SYSTERR')
            """, nativeQuery = true)
    Page<Object[]> getDailySmsSummary(@Param("msgAccId") UUID msgAccId, @Param("msgCreatedDate") Date msgCreatedDate, @Param("msgCreatedFromDate") Date msgCreatedFromDate, @Param("msgCreatedToDate") Date msgCreatedToDate, @Param("msgSalesUserId") UUID msgSalesUserId, @Param("msgResellerId") UUID msgResellerId, Pageable pageable);


    /** Same source as {@link #getDailySmsSummary}; total is the number of statuses (it used to count every message). */
    @Query(value = """
            SELECT rpt_status, cast(SUM(rpt_pages) as int), cast(SUM(rpt_cost) as numeric)
            FROM msg.rpt_daily_status
            WHERE (cast(:msgAccId as uuid) is null or rpt_acc_id = cast(:msgAccId as uuid))
              and rpt_date >= coalesce(cast(:msgCreatedFromDate as date), cast(:msgCreatedDate as date))
              and rpt_date <= (case when cast(:msgCreatedFromDate as date) is not null
                                    then cast(:msgCreatedToDate as date) else cast(:msgCreatedDate as date) end)
              and (cast(:msgSalesUserId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_created_by = cast(:msgSalesUserId as uuid)))
              and (cast(:msgResellerId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_reseller_id = cast(:msgResellerId as uuid)))
            GROUP BY rpt_status
            ORDER BY rpt_status DESC
            """, countQuery = """
            SELECT count(distinct rpt_status) FROM msg.rpt_daily_status
            WHERE (cast(:msgAccId as uuid) is null or rpt_acc_id = cast(:msgAccId as uuid))
              and rpt_date >= coalesce(cast(:msgCreatedFromDate as date), cast(:msgCreatedDate as date))
              and rpt_date <= (case when cast(:msgCreatedFromDate as date) is not null
                                    then cast(:msgCreatedToDate as date) else cast(:msgCreatedDate as date) end)
              and (cast(:msgSalesUserId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_created_by = cast(:msgSalesUserId as uuid)))
              and (cast(:msgResellerId as uuid) is null or exists (select 1 from js_core.jsc_accounts
                     where acc_id = rpt_acc_id and acc_reseller_id = cast(:msgResellerId as uuid)))
            """, nativeQuery = true)
    Page<Object[]> getStatusSmsSummary(@Param("msgAccId") UUID msgAccId, @Param("msgCreatedDate") Date msgCreatedDate, @Param("msgCreatedFromDate") Date msgCreatedFromDate, @Param("msgCreatedToDate") Date msgCreatedToDate, @Param("msgSalesUserId") UUID msgSalesUserId, @Param("msgResellerId") UUID msgResellerId, Pageable pageable);


}
