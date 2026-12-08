package com.spa.smart_gate_springboot.account_setup.account;

import jakarta.transaction.Transactional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.UUID;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    List<Account> findByAccResellerId(UUID resellerId);

    /** [resellerId, count] of accounts that are ACTIVE (a null status counts as ACTIVE) per reseller. */
    @Query("""
            select a.accResellerId, count(a) from jsc_accounts a
            where a.accResellerId in :resellerIds
              and (a.accStatus = :active or a.accStatus is null)
            group by a.accResellerId
            """)
    List<Object[]> countActiveByResellerIds(@Param("resellerIds") java.util.Collection<UUID> resellerIds,
                                            @Param("active") AcStatus active);

    List<Account> findByAccCreatedBy(UUID usrId);


    @Query(value = """
            select * from  js_core.jsc_accounts a
            where cast( a.acc_reseller_id as UUID) = cast( :resellerId as UUID)
              and not exists (
                select 1 from  msg.shortcode_setup s
                where s.sh_acc_id = a.acc_id
              )
            """, nativeQuery = true)
    List<Account> getAccountsWithoutSenderIdBcp(@Param("resellerId") UUID resellerId);

    @Query(value = """
            select * from  js_core.jsc_accounts a
            where cast( a.acc_reseller_id as UUID) = cast( :resellerId as UUID)
            """, nativeQuery = true)
    List<Account> getAccountsWithoutSenderId(@Param("resellerId") UUID resellerId);

    List<Account> findByAccToDisableOnDateAfterAndAccDeliveryUrlNotNull(Date date);


    @Query(value = """
            select * from  js_core.jsc_accounts a
            where             1=1
               and case when cast( :accAccId as UUID) is not null then a.acc_id   = cast( :accAccId as UUID) else 1=1 end
              and case when :accName is not null then acc_name ilike :accName else 1=1 end
              and case when :accStatus is not null then acc_status = :accStatus else 1=1 end
                AND ( case when   cast ( :accCreatedDate as DATE)   is not null then cast(acc_created_date as date) = cast(  :accCreatedDate as Date) else 1=1 end )
                AND ( case when   cast ( :accDateFrom as DATE)   is not null then cast(acc_created_date as date) between  cast(  :accDateFrom as Date) and cast(  :accDateTo as Date) else 1=1 end )
              and case when :accOfficeMobile is not null then acc_office_mobile ilike :accOfficeMobile else 1=1 end
            """, nativeQuery = true)
    List<Account> filterAccounts(@Param("accName") String accName, @Param("accStatus") String accStatus, @Param("accAccId") UUID accAccId, @Param("accCreatedDate") Date accCreatedDate, @Param("accDateFrom") Date accDateFrom, @Param("accDateTo") Date accDateTo, @Param("accOfficeMobile") String accOfficeMobile

    );


    @Query(value = """
            select sum(acc_msg_bal) from js_core.jsc_accounts a where acc_reseller_id = :resellerId
            """, nativeQuery = true)
    BigDecimal getAccountBalancesForReseller(UUID resellerId);

    /**
     * Account census grouped by status for the overview cards. Native query: {@code acc_status} is
     * persisted as the enum ORDINAL (an integer column), so each row is {@code [ordinal, count]} and
     * the caller maps the ordinal back to {@link AcStatus}. (A JPQL projection of the enum + group-by
     * fails Hibernate 6.1's query validation at boot, hence native.)
     */
    @Query(nativeQuery = true, value = """
            select acc_status, count(*) from js_core.jsc_accounts group by acc_status
            """)
    List<Object[]> countByStatus();

    @Query(nativeQuery = true, value = """
            select acc_status, count(*) from js_core.jsc_accounts
            where acc_reseller_id = :resellerId group by acc_status
            """)
    List<Object[]> countByStatusForReseller(@Param("resellerId") UUID resellerId);

    /** Total units held across every account (platform units-in-circulation, account side). */
    // NB: HQL entity name is "jsc_accounts" (see @Entity(name=...) on Account), NOT the class name.
    @Query("select coalesce(sum(a.accMsgBal), 0) from jsc_accounts a")
    BigDecimal sumAllAccountMsgBal();

    /**
     * Atomic, guarded unit debit. The {@code acc_msg_bal >= :dedAmt} predicate makes the subtract
     * refuse to run when it would drive the balance negative, and Postgres takes a row-level write
     * lock for the duration of the single UPDATE — so two concurrent debits serialise on the row
     * instead of both reading a stale balance. Returns the number of rows updated: 1 = debited,
     * 0 = insufficient units (or account not found). Callers MUST treat 0 as "not charged".
     */
    @Modifying
    @Transactional
    @Query(value = """
            update js_core.jsc_accounts set acc_msg_bal = acc_msg_bal - :dedAmt
            where acc_id = :accId and acc_msg_bal >= :dedAmt
            """, nativeQuery = true)
    int updateAccountMsgBal(@Param("accId") UUID accId, @Param("dedAmt") BigDecimal dedAmt);


    @Modifying
    @Transactional
    @Query(value = """
            update js_core.jsc_accounts set acc_msg_bal = acc_msg_bal + :msgCostId where acc_id = :msgAccId
            """, nativeQuery = true)
    void refundCostCharged(@Param("msgAccId") UUID msgAccId,@Param("msgCostId") BigDecimal msgCostId);

    List<Account> findAllByAccResellerId(UUID rsId);

    // Targeted single-column write: saving the whole entity here would write back a stale acc_msg_bal
    // and undo a debit that landed in between.
    @Transactional
    @Modifying
    @Query(value = """
            update js_core.jsc_accounts set acc_smpp_enabled = :enabled where acc_id = :accId
            """, nativeQuery = true)
    void updateSmppEnabled(@Param("accId") UUID accId, @Param("enabled") boolean enabled);

    @Transactional
    @Modifying
    @Query(value = """
            update js_core.jsc_accounts a set acc_smpp_enabled = true
            where a.acc_smpp_enabled is distinct from true
              and exists(select 1 from smpp.smpp_connections c
                         where c.acc_id = a.acc_id and c.is_active and c.connection_type = 'SERVER')
            """, nativeQuery = true)
    int backfillSmppEnabled();


    /**
     * Accounts owed an API key: none yet, ACTIVE (null counts as ACTIVE), and not under a deleted reseller —
     * the same rule {@code ApiKeyService.createApiKey} enforces, so the 10s backfill doesn't retry forever.
     */
    @Query("""
            select a from jsc_accounts a
            where (a.accStatus is null or a.accStatus = :active)
              and not exists (select 1 from api_key k where k.apiAccId = a.accId)
              and not exists (select 1 from Reseller r where r.rsId = a.accResellerId and r.rsStatus = 'DELETED')
            """)
    List<Account> fetchAccountsWithoutApiKeys(@Param("active") AcStatus active);


    /**
     * Active accounts whose balance is at or below their reorder level ({@code acc_reorder_level},
     * or {@code defaultThreshold} when the account has not set one) and that have not been
     * alerted since {@code alertBefore} (i.e. due for a low-balance alert). Used by the
     * {@code LowBalanceAlertCron} to throttle alerts to one per account per interval.
     * <p>
     * Only accounts that attempted to send at least one SMS since {@code sentSince} (the caller
     * passes EAT midnight, i.e. "today") are returned, so dormant accounts are never alerted.
     * {@code sentSince} comes from the JVM clock rather than the database's {@code current_date},
     * whose day boundary follows the Postgres session zone — see {@code AppTime}.
     */
    @Query(nativeQuery = true, value = """
            select * from js_core.jsc_accounts a
            where a.acc_msg_bal <= coalesce(a.acc_reorder_level, :defaultThreshold)
              and coalesce(a.acc_reorder_level, :defaultThreshold) > 0
              and a.acc_deleted_date is null
              and (a.acc_last_low_bal_alert is null or a.acc_last_low_bal_alert <= :alertBefore)
              and exists (
                    select 1 from msg.message_queue_arc m
                    where m.msg_acc_id = a.acc_id
                      and m.msg_created_date >= :sentSince
              )
            """)
    List<Account> findAccountsForLowBalanceAlert(@Param("defaultThreshold") BigDecimal defaultThreshold,
                                                 @Param("alertBefore") java.time.LocalDateTime alertBefore,
                                                 @Param("sentSince") java.time.LocalDateTime sentSince);


    @Modifying
    @Transactional
    @Query(nativeQuery = true, value = """
            update js_core.jsc_accounts set acc_last_low_bal_alert = :alertTime where acc_id = :accId
            """)
    void updateLowBalanceAlertTime(@Param("accId") UUID accId, @Param("alertTime") java.time.LocalDateTime alertTime);

    /**
     * Sets (or, with null, clears back to the platform default) the account's low-balance reorder
     * level. Single-column UPDATE for the same reason as {@link #updateSmppEnabled}: saving the
     * entity would write back a stale {@code acc_msg_bal}.
     */
    @Modifying(clearAutomatically = true) // so the re-read in the same request sees the new level
    @Transactional
    @Query(nativeQuery = true, value = """
            update js_core.jsc_accounts set acc_reorder_level = cast(:level as bigint) where acc_id = :accId
            """)
    void updateReorderLevel(@Param("accId") UUID accId, @Param("level") Long level);
}
