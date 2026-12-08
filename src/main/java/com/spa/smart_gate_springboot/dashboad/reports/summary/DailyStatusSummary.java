package com.spa.smart_gate_springboot.dashboad.reports.summary;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One row per day x account x status of {@code msg.message_queue_arc}: what the daily-usage and
 * status-usage reports read instead of re-aggregating the raw archive on every click (which took
 * 18-37s for a month on prod by 2026-12). Written only by {@link DailyStatusSummaryService}, which
 * rebuilds recent days on a schedule — never edit rows by hand.
 */
@Entity(name = "rpt_daily_status")
@Table(name = "rpt_daily_status", schema = "msg")
@Getter
@Setter
public class DailyStatusSummary {

    @EmbeddedId
    private Key id;

    /** Messages (rows) — the reports show pages, this is kept for anything that wants a count. */
    @Column(name = "rpt_msg_count", nullable = false)
    private Long msgCount;

    /** coalesce(msg_page, ceil(len/150)) summed — the "No. of messages" figure the reports show. */
    @Column(name = "rpt_pages", nullable = false)
    private Long pages;

    /** SUM(msg_cost_id). */
    @Column(name = "rpt_cost", precision = 38, scale = 2, nullable = false)
    private BigDecimal cost;

    @Column(name = "rpt_refreshed_at", nullable = false)
    private LocalDateTime refreshedAt;

    @Embeddable
    @Getter
    @Setter
    public static class Key implements Serializable {
        @Column(name = "rpt_date", nullable = false)
        private LocalDate date;
        @Column(name = "rpt_acc_id", nullable = false)
        private UUID accId;
        /** msg_status, '' when null. */
        @Column(name = "rpt_status", nullable = false, length = 255)
        private String status;

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && java.util.Objects.equals(date, k.date)
                    && java.util.Objects.equals(accId, k.accId) && java.util.Objects.equals(status, k.status);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(date, accId, status);
        }
    }
}
