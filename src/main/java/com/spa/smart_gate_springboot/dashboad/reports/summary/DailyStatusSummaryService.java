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
 * Airtel fallback and resend-on-credit rewrite rows up to 3 days old. Hence the cadences, which never
 * overlap: today and yesterday every 2 minutes (what the reports show is at most that stale), the six
 * days before that every 30 minutes, back to 35 days nightly. The first boot on an empty table
 * backfills all history.
 *
 * <p><b>One transaction per day, never per range.</b> Scanning a day of the archive takes seconds; a
 * multi-day range in one transaction held a pooled connection past Hikari's 30 s leak threshold
 * (the 9-day refresh took ~33 s on prod, 2026-12-08) and pinned vacuum on the archive the whole time.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DailyStatusSummaryService {

    /** A range slower than this is logged at INFO, so its cost shows in the prod log. */
    private static final long SLOW_RANGE_MS = 10_000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /**
     * One day's rebuild at a time: two overlapping rebuilds of the same day would collide on the
     * primary key. Held per day, so the 2-minute refresh can slip in between the days of a long one.
     */
    private final ReentrantLock lock = new ReentrantLock();

    @Scheduled(initialDelay = 60_000, fixedDelay = 120_000)
    public void refreshRecent() {
        LocalDate today = AppTime.today();
        refreshDays(today.minusDays(1), today.plusDays(1));
    }

    /** Days -8..-2. Today and yesterday belong to {@link #refreshRecent()}. */
    @Scheduled(initialDelay = 300_000, fixedDelay = 1_800_000)
    public void refreshWeek() {
        LocalDate today = AppTime.today();
        refreshDays(today.minusDays(8), today.minusDays(1));
    }

    /** Days -35..-9. Anything newer belongs to {@link #refreshWeek()} or {@link #refreshRecent()}. */
    @Scheduled(cron = "0 15 2 * * *", zone = "Africa/Nairobi")
    public void refreshMonth() {
        LocalDate today = AppTime.today();
        refreshDays(today.minusDays(35), today.minusDays(8));
    }

    /** First boot with an empty table: fill all history, a day per transaction, off the boot thread. */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillIfEmpty() {
        Thread t = new Thread(() -> {
            try {
                Integer any = jdbc.queryForObject("select count(*) from (select 1 from msg.rpt_daily_status limit 1) x", Integer.class);
                if (any != null && any > 0) return;
                java.sql.Timestamp first = jdbc.queryForObject("select min(msg_created_date) from msg.message_queue_arc", java.sql.Timestamp.class);
                if (first == null) return;
                LocalDate from = first.toLocalDateTime().toLocalDate();
                log.info("[rpt-summary] backfilling daily status summary from {}", from);
                refreshDays(from, AppTime.today().plusDays(1));
                log.info("[rpt-summary] backfill done");
            } catch (Exception e) {
                log.error("[rpt-summary] backfill failed — the scheduled refreshes still cover recent days", e);
            }
        }, "rpt-summary-backfill");
        t.setDaemon(true);
        t.start();
    }

    /** Rebuild every day in [from, toExclusive), one transaction per day. Never throws. */
    public void refreshDays(LocalDate from, LocalDate toExclusive) {
        long t0 = System.currentTimeMillis();
        int rows = 0, failed = 0;
        for (LocalDate day = from; day.isBefore(toExclusive); day = day.plusDays(1)) {
            int n = rebuildDay(day);
            if (n < 0) failed++;
            else rows += n;
        }
        long ms = System.currentTimeMillis() - t0;
        if (ms >= SLOW_RANGE_MS || failed > 0) {
            log.info("[rpt-summary] rebuilt {}..{} ({} rows, {} day(s) failed) in {}ms", from, toExclusive, rows, failed, ms);
        } else {
            log.debug("[rpt-summary] rebuilt {}..{} ({} rows) in {}ms", from, toExclusive, rows, ms);
        }
    }

    /** Delete and re-aggregate one day in one transaction. Returns the rows written, or -1 if it failed. */
    private int rebuildDay(LocalDate day) {
        lock.lock();
        try {
            Integer rows = tx.execute(status -> {
                jdbc.update("delete from msg.rpt_daily_status where rpt_date = ?", Date.valueOf(day));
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
                        Timestamp.valueOf(day.atStartOfDay()), Timestamp.valueOf(day.plusDays(1).atStartOfDay()));
            });
            return rows == null ? 0 : rows;
        } catch (Exception e) {
            log.error("[rpt-summary] rebuild of {} failed", day, e);
            return -1;
        } finally {
            lock.unlock();
        }
    }
}
