package com.spa.smart_gate_springboot.messaging.send_message.smpp;

import com.spa.smart_gate_springboot.MQRes.RMQPublisher;
import com.spa.smart_gate_springboot.account_setup.smpp.SmppConnectionRepo;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArc;
import com.spa.smart_gate_springboot.messaging.send_message.MsgMessageQueueArcRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.TextUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Sends to Tanzanian numbers through the SMPP gateway instead of Safaricom/Airtel, which cannot deliver
 * them. The decision is made on the recipient alone ({@link #isTanzanian}); the gateway then submits over
 * an upstream CLIENT connection (e.g. "AIM TZ").
 *
 * <h3>Which connection</h3>
 * The tenant's own route first — the gateway picks the account's active CLIENT connection, else its
 * reseller's ({@code SmppGatewayService.resolveConnection}), so we leave {@code connectionId} null and send
 * {@code accId}/{@code resellerId}. Only when the tenant has none do we pin the platform route,
 * {@code smpp.tz.connection-id}: system SMS (reseller alerts, scheduled notifications) and accounts with
 * no upstream of their own. With neither, the send fails as {@code ERROR} rather than going to Safaricom.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SmppRouteService {

    /** The gateway's {@code MQConfig.SEND_REQUEST_QUEUE}. */
    public static final String SEND_REQUEST_QUEUE = "smpp.send.requests";
    private static final String CLIENT = "CLIENT";

    private final RMQPublisher rmqPublisher;
    private final SmppConnectionRepo smppConnectionRepo;
    private final MsgMessageQueueArcRepository arcRepository;

    /** Upstream CLIENT connection for a TZ send whose tenant has none. Blank = no platform fallback. */
    @Value("${smpp.tz.connection-id:}")
    private String platformConnectionId;

    /** 255 + 9 digits (any of 255…, +255…, with spaces/dashes). Local 0… numbers are Kenyan by convention. */
    public static boolean isTanzanian(String msisdn) {
        if (msisdn == null) return false;
        String digits = msisdn.replaceAll("\\D", "");
        return digits.length() == 12 && digits.startsWith("255");
    }

    /**
     * Billed send of an arc that is already persisted and debited, in {@code PENDING_PROCESSING}. Marks it
     * {@code SENT} once queued to the gateway, or {@code ERROR} (so the retry cron re-drives it) when there
     * is no route or the publish fails. Never throws.
     */
    public void sendArc(MsgMessageQueueArc arc) {
        String reason;
        try {
            boolean tenantRoute = hasTenantRoute(arc.getMsgAccId(), arc.getMsgResellerId());
            UUID connectionId = tenantRoute ? null : platformRoute();
            if (!tenantRoute && connectionId == null) {
                reason = "NO_SMPP_ROUTE: no active CLIENT connection for the tenant and smpp.tz.connection-id is not set";
                log.error("[SMPP] {} — acc {} reseller {} to {}", reason, arc.getMsgAccId(), arc.getMsgResellerId(),
                        arc.getMsgSubMobileNo());
                arcRepository.markSmppDispatch(arc.getMsgCode(), "ERROR", reason);
                return;
            }
            publish(SmppOutboundRequest.builder()
                    .messageId(arc.getMsgId())
                    .sourceAddr(arc.getMsgSenderIdName() == null ? null : arc.getMsgSenderIdName().trim())
                    .destinationAddr(digits(arc.getMsgSubMobileNo()))
                    .messageText(arc.getMsgMessage())
                    .connectionId(connectionId)
                    .accId(arc.getMsgAccId())
                    .resellerId(arc.getMsgResellerId())
                    .registeredDelivery(1)
                    .build());
            arcRepository.markSmppDispatch(arc.getMsgCode(), "SENT",
                    connectionId == null ? "SMPP: queued to tenant route" : "SMPP: queued to platform route");
        } catch (Exception e) {
            reason = "SMPP_PUBLISH_FAILED: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage());
            log.error("[SMPP] publish failed for arc {} (msgCode {})", arc.getMsgId(), arc.getMsgCode(), e);
            arcRepository.markSmppDispatch(arc.getMsgCode(), "ERROR", reason);
        }
    }

    /**
     * Unbilled system SMS (OTP, alerts) with no arc. Uses the given tenant's route, else the platform's.
     * Returns false when there is no route; throws only if the publish itself fails.
     */
    public boolean sendSystem(String msisdn, String message, String senderId, UUID accId, UUID resellerId) {
        boolean tenantRoute = hasTenantRoute(accId, resellerId);
        UUID connectionId = tenantRoute ? null : platformRoute();
        if (!tenantRoute && connectionId == null) {
            log.error("[SMPP] no route for system SMS to {} — no CLIENT connection for acc {} / reseller {} and "
                    + "smpp.tz.connection-id is not set", msisdn, accId, resellerId);
            return false;
        }
        publish(SmppOutboundRequest.builder()
                .messageId(UUID.randomUUID())
                .sourceAddr(senderId)
                .destinationAddr(digits(msisdn))
                .messageText(message)
                .connectionId(connectionId)
                .accId(accId)
                .resellerId(resellerId)
                .registeredDelivery(1)
                .build());
        log.info("[SMPP] system SMS to {} queued ({})", msisdn, connectionId == null ? "tenant route" : "platform route");
        return true;
    }

    /** The configured platform connection, or null when none is set. */
    private UUID platformRoute() {
        return TextUtils.isEmpty(platformConnectionId) ? null : UUID.fromString(platformConnectionId.trim());
    }

    /** Mirrors the gateway's resolveConnection: an active CLIENT row on the account, else on the reseller. */
    private boolean hasTenantRoute(UUID accId, UUID resellerId) {
        return (accId != null && smppConnectionRepo.existsByAccIdAndConnectionTypeAndIsActiveTrue(accId, CLIENT))
                || (resellerId != null
                && smppConnectionRepo.existsByResellerIdAndConnectionTypeAndIsActiveTrue(resellerId, CLIENT));
    }

    private void publish(SmppOutboundRequest request) {
        rmqPublisher.publishToOutQueue(request, SEND_REQUEST_QUEUE);
    }

    private static String digits(String msisdn) {
        return msisdn == null ? null : msisdn.replaceAll("\\D", "");
    }
}
