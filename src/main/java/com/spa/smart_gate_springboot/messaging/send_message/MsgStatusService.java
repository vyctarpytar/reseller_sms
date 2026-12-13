package com.spa.smart_gate_springboot.messaging.send_message;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.spa.smart_gate_springboot.utils.AppTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The list of message statuses behind the status filter, kept in {@code msg.msg_status_catalog} so no
 * request ever runs {@code SELECT DISTINCT msg_status} over {@code message_queue_arc}. That query,
 * parameterised, walked ~2M rows (7.5 s warm, 20 s+ under load) and pinned a pool connection past the
 * Hikari leak threshold on every page that loaded the filter bar.
 *
 * <ul>
 *   <li><b>Seed:</b> {@link #syncFromArc()} after startup, and every 30 min, for statuses written by
 *       something other than this app (the SMPP gateway writes arc rows straight from its own repo).</li>
 *   <li><b>Grow:</b> code that stores a carrier-supplied status calls {@link #register}; a status we
 *       already know costs one in-memory set lookup.</li>
 *   <li><b>Read:</b> {@link #all()} is cached; the cache is dropped whenever a new status is added.</li>
 * </ul>
 * Everything here is best-effort: a failure logs and never breaks the send or DLR path calling it.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MsgStatusService {

    private static final String KEY = "all";
    private static final int MAX_LEN = 255; // msg_status is varchar(255)

    /**
     * Distinct values by hopping the msg_status index: one seek per distinct status (~20 on prod, 79
     * buffer hits), however many millions of rows the arc holds. Never replace with a plain DISTINCT.
     */
    private static final String SYNC_SQL = """
            insert into msg.msg_status_catalog (ms_status, ms_first_seen)
            with recursive t as (
              (select msg_status from msg.message_queue_arc where msg_status is not null order by msg_status limit 1)
              union all
              select (select m.msg_status from msg.message_queue_arc m where m.msg_status > t.msg_status
                      order by m.msg_status limit 1)
              from t where t.msg_status is not null
            )
            select msg_status, ? from t where msg_status is not null
            on conflict (ms_status) do nothing
            """;

    private final JdbcTemplate jdbc;

    /** Statuses known to be in the table: the hot-path guard that keeps register() off the database. */
    private final Set<String> known = ConcurrentHashMap.newKeySet();

    /** Safety net for rows written by another process; also keeps the list fresh after a rollback. */
    private final Cache<String, List<String>> cache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(10))
            .maximumSize(1)
            .build();

    /** Sorted statuses for the filter dropdown. Cached; a read costs the small table at most once per 10 min. */
    public List<String> all() {
        List<String> cached = cache.getIfPresent(KEY);
        if (cached != null) return cached;
        List<String> loaded = List.copyOf(
                jdbc.queryForList("select ms_status from msg.msg_status_catalog order by ms_status", String.class));
        known.addAll(loaded);
        if (!loaded.isEmpty()) cache.put(KEY, loaded); // never pin an empty list from before the seed finished
        return loaded;
    }

    /** Record a status we just stored on a message. Cheap when already known; never throws. */
    public void register(String status) {
        if (status == null) return;
        String s = status.trim();
        if (s.isEmpty() || s.length() > MAX_LEN || known.contains(s)) return;
        try {
            jdbc.update("insert into msg.msg_status_catalog (ms_status, ms_first_seen) values (?, ?) on conflict (ms_status) do nothing",
                    s, Timestamp.valueOf(AppTime.now()));
            known.add(s);
            cache.invalidate(KEY);
            log.info("[msg-status] new status registered: {}", s);
        } catch (Exception e) {
            log.warn("[msg-status] could not register status '{}': {}", s, e.getMessage()); // retried on its next sighting
        }
    }

    /** After startup, off the boot thread: fill the table from the arc (a no-op once it is complete). */
    @EventListener(ApplicationReadyEvent.class)
    public void seedAfterStartup() {
        Thread t = new Thread(this::syncFromArc, "msg-status-seed");
        t.setDaemon(true);
        t.start();
    }

    /** Idempotent and cheap (see {@link #SYNC_SQL}); picks up statuses the gateway wrote directly. */
    @Scheduled(initialDelay = 1_800_000, fixedDelay = 1_800_000)
    public void syncFromArc() {
        try {
            int added = jdbc.update(SYNC_SQL, Timestamp.valueOf(AppTime.now()));
            cache.invalidate(KEY);
            all(); // load the cache and the known-set now, before the first request needs them
            log.info("[msg-status] sync from arc: {} new, {} known", added, known.size());
        } catch (Exception e) {
            log.error("[msg-status] sync from arc failed — the dropdown keeps what is already in the table", e);
        }
    }
}
