package com.spa.smart_gate_springboot.messaging.send_message;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Every distinct {@code msg_status} the platform has seen. Exists so the status dropdown never has to
 * ask {@code message_queue_arc} (millions of rows) "what are your distinct statuses". Written only by
 * {@link MsgStatusService}; the entity is here so {@code ddl-auto} creates the table, and all access
 * goes through JDBC.
 */
@Entity(name = "msg_status_catalog")
@Table(name = "msg_status_catalog", schema = "msg")
@Getter
@Setter
public class MsgStatusCatalog {

    @Id
    @Column(name = "ms_status", length = 255, nullable = false)
    private String status;

    /** AppTime (EAT) of the first sighting; never a DB default (the DB session is UTC). */
    @Column(name = "ms_first_seen", nullable = false)
    private LocalDateTime firstSeen;
}
