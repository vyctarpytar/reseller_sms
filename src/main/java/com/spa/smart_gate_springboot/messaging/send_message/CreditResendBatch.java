package com.spa.smart_gate_springboot.messaging.send_message;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;
import java.util.UUID;

/**
 * One message on {@link com.spa.smart_gate_springboot.MQRes.MQConfig#CREDIT_RESEND_BATCH}: arcs of one
 * account that the top-up resend has already debited and stamped PENDING_PROCESSING. Ids only — the
 * consumer re-reads the rows, so the arc stays the source of truth.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class CreditResendBatch {
    private UUID accId;
    private List<UUID> arcIds;
}
