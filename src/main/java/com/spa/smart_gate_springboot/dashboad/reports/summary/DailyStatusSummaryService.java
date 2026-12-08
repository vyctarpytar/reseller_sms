package com.spa.smart_gate_springboot.dashboad.reports.summary;

import com.spa.smart_gate_springboot.utils.AppTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps {@code msg.rpt_daily_status} in step with the archive. A day is rebuilt whole — delete its
 * rows and re-aggregate, in one transaction — so readers always see a consistent day and there is no
 * per-message bookkeeping on the hot send/DLR paths.
 *
 * <p>Statuses keep changing after the send: DLRs land minutes to ~48h later, and the retry cron,
 * Airtel fallback and resend-on-credit rewrite rows up to 3 days old. Hence the cadences: today and
 * yesterday every 2 minutes (what the reports show is at most that stale), the last 8 days every
 * 30 minutes, the last 35 days nightly. The first boot on an empty table backfills all history.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DailyStatusSummaryService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** One rebuild at a time: two overlapping rebuilds of the same day would double its rows. */
    private final ReentrantLock lock = new ReentrantLock();

    @Scheduled(initialDelay = 60_000, fixedDelay = 120_000)
    public void refreshRecent() {
        refreshDays(AppTime.today().minusDays(1), AppTime.today().plusDays(1));
    }

    @Scheduled(initialDelay = 300_000, fixedDelay = 1_800_000)
    public void refreshWeek() {
        refreshDays(AppTime.today().minusDays(8), AppTime.today().plusDays(1));
    }

    @Scheduled(cron = "0 15 2 * * *", zone = "Africa/Nairobi")
    public void refreshMonth() {
        refreshDays(AppTime.today().minusDays(35), AppTime.today().plusDays(1));
    }

    /** First boot with an empty table: fill all history, a month per transaction, off the boot thread. */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillIfEmpty() {
        Thread t = new Thread(() -> {
            try {
                Integer any = jdbc.queryForObject("select count(*) from (select 1 from msg.rpt_daily_status limit 1) x", Integer.class);
                if (any != null && any > 0) return;
                java.sql.Timestamp first = jdbc.queryForObject("select min(msg_created_date) from msg.message_queue_arc", java.sql.Timestamp.class);
                if (first == null) return;
                LocalDate from = first.toLocalDateTime().toLocalDate().withDayOfMonth(1);
                LocalDate end = AppTime.today().plusDays(1);
                log.info("[rpt-summary] backfilling daily status summary from {}", from);
                while (from.isBefore(end)) {
                    LocalDate to = from.plusMonths(1).isAfter(end) ? end : from.plusMonths(1);
                    refreshDays(from, to);
                    from = to;
                }
                log.info("[rpt-summary] backfill done");
            } catch (Exception e) {
                log.error("[rpt-summary] backfill failed — the scheduled refreshes still cover recent days", e);
            }
        }, "rpt-summary-backfill");
        t.setDaemon(true);
        t.start();
    }

    /** Rebuild every day in [from, toExclusive). Never throws. */
    public void refreshDays(LocalDate from, LocalDate toExclusive) {
        lock.lock();
        long t0 = System.currentTimeMillis();
        try {
            Integer rows = tx.execute(status -> {
                jdbc.update("delete from msg.rpt_daily_status where rpt_date >= ? and rpt_date < ?",
                        Date.valueOf(from), Date.valueOf(toExclusive));
                // Half-open timestamp range on msg_created_date so the index serves it; the date bounds
                // are bound from the JVM (EAT), never the DB clock.
                return jdbc.update("""
                        insert into msg.rpt_daily_status
                               (rpt_date, rpt_acc_id, rpt_status, rpt_msg_count, rpt_pages, rpt_cost, rpt_refreshed_at)
                        select cast(msg_created_date as date), msg_acc_id, coalesce(msg_status, ''),
                               count(*),
                               coalesce(sum(coalesce(msg_page, ceiling(cast(length(msg_message) as numeric) / 150))), 0),
                               coalesce(sum(msg_cost_id), 0),
                               ?
                        from msg.message_queue_arc
                        where msg_created_date >= ? and msg_created_date < ?
                          and msg_acc_id is not null
                        group by 1, 2, 3
                        """, Timestamp.valueOf(AppTime.now()),
                        Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(toExclusive.atStartOfDay()));
            });
            log.debug("[rpt-summary] rebuilt {}..{} ({} rows) in {}ms", from, toExclusive, rows, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            log.error("[rpt-summary] rebuild of {}..{} failed", from, toExclusive, e);
        } finally {
            lock.unlock();
        }
    }
}
