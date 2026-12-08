package com.spa.smart_gate_springboot.messaging.send_message.smpp;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/**
 * The JSON the SMPP gateway ({@code sms_smmp_gateway}) consumes from {@value SmppRouteService#SEND_REQUEST_QUEUE}
 * as its {@code com.smmp.gateway.dto.OutboundSmsDto}. Only the fields we set are declared; property names
 * must match the gateway's exactly (its listener infers the type from the method parameter, so our class
 * name in {@code __TypeId__} is ignored).
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SmppOutboundRequest {
    /**
     * For a billed send this is the arc's {@code msg_id}: the gateway writes the carrier DLR back onto
     * {@code msg.message_queue_arc} {@code WHERE msg_id = messageId}. A system SMS has no arc, so it
     * carries a fresh UUID and that update simply matches nothing.
     */
    private UUID messageId;
    private String sourceAddr;
    private String destinationAddr;
    private String messageText;
    /** Null lets the gateway pick the tenant's CLIENT connection; set only to pin the platform route. */
    private UUID connectionId;
    private UUID accId;
    private UUID resellerId;
    /** 1 = ask the upstream SMSC for a delivery receipt. */
    private Integer registeredDelivery;
}
