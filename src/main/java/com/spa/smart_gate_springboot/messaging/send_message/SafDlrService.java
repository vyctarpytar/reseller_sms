package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.utils.AppTime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.spa.smart_gate_springboot.MQRes.MQConfig;
import com.spa.smart_gate_springboot.account_setup.blacklist.BlackListService;
import com.spa.smart_gate_springboot.messaging.send_message.airtel.AiretelService;
import com.spa.smart_gate_springboot.messaging.send_message.dtos.SmsDlr;
import com.spa.smart_gate_springboot.messaging.send_message.safaricom_sdp.safaricom.dto.Datum;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.TextUtils;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;


@Service
@RequiredArgsConstructor
@EnableRabbit
@Slf4j
public class SafDlrService {

    private final ObjectMapper objectMapper;
    private final MsgMessageQueueArcRepository msgRepo;
    private final BlackListService blackListService;
    private final AiretelService airetelService;
    private final SmppDlrNotifier smppDlrNotifier;
    private final MsgStatusService msgStatusService;


    @RabbitListener(queues = {MQConfig.INCOMING_SMS_DLR}, containerFactory = "rabbitListenerContainerFactory")
    public void consumeMessage(Channel channel, Message message) {
        // Process SYNCHRONOUSLY on the consumer thread that owns this Channel (no taskExecutor hand-off),
        // so the ack is issued on the right thread and the finally block guarantees it. A delivery report
        // is best-effort status metadata — on failure we ack-and-log instead of requeueing. The old code
        // nacked with requeue=true (and multiple=true) on every error, turning one poison DLR into an
        // infinite redelivery loop with no DLQ and no attempt cap.
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        try {
            consumerAction(message);
        } catch (Exception e) {
            log.error("Error at Updating DNRs : {}", e.getMessage(), e);
        } finally {
            ack(channel, deliveryTag);
        }
    }

    private void consumerAction(Message message) {
        byte[] payload = message.getBody();
        log.debug("Safaricom response: {}", new String(payload, StandardCharsets.UTF_8)); // ~1 per sent SMS

        SmsDlr res;
        try {
            res = objectMapper.readValue(payload, SmsDlr.class);
        } catch (IOException exc) {
            throw new RuntimeException(exc);
        }
        log.debug("safaricom res: {} ", res); // ~1 per sent SMS

        if (res == null || TextUtils.isEmpty(res.getRequestId())) {
            return;
        }

        String msgCode = null;
        String msgStatus = null;
        String msgmsisdn = null;
        for (Datum data : res.getRequestParam().getData()) {
            if (data.getName().equalsIgnoreCase("correlatorId")) {
                msgCode = data.getValue();
            } else if (data.getName().equalsIgnoreCase("Msisdn")) {
                msgmsisdn = data.getValue();
            } else if (data.getName().equalsIgnoreCase("Description")) {
                msgStatus = data.getValue();
            }
        }

        if (TextUtils.isEmpty(msgCode) && TextUtils.isEmpty(msgStatus)) {
            log.error("CorrelatorId and Description are empty");
            return;
        }

        updateDeliveryNote(msgStatus, res.getRequestId(), msgmsisdn, msgCode);
    }

    /** Ack a delivery on the consumer thread that owns the Channel — exactly once, never throwing. */
    private void ack(Channel channel, long deliveryTag) {
        try {
            if (channel.isOpen()) {
                channel.basicAck(deliveryTag, false);
            } else {
                log.warn("DLR channel closed before ack of delivery {} — broker will redeliver", deliveryTag);
            }
        } catch (IOException e) {
            log.error("Failed to ack DLR delivery {}: {}", deliveryTag, e.getMessage());
        }
    }

    public void updateDeliveryNote(String msgStatus, String msgRequestId, String msisdn, String msgCode) {
        // Delivery time comes from this JVM in EAT, never the DB clock — the SMPP gateway reads
        // msg_delivered_date straight back out into the downstream `done date:` receipt field.
        msgRepo.updateDeliverNote(msgStatus, msgRequestId, msisdn, msgCode, AppTime.now());
        msgStatusService.register(msgStatus); // carrier-supplied text: add it to the dropdown the first time it appears
        // After the update has committed: an SMPP client's receipt goes out now, not on the next sweep.
        smppDlrNotifier.afterDlr(msgCode, msisdn);

        if ("SenderName Blacklisted".equalsIgnoreCase(msgStatus)) {
            blackListService.addToBlacklist(msisdn);
        }

        // Safaricom can't reach this subscriber — from now on route them through Airtel.
        if (AiretelService.DELIVERY_IMPOSSIBLE.equalsIgnoreCase(msgStatus)) {
            airetelService.recordDeliveryImpossible(msisdn);
        } else if ("DeliveredToTerminal".equalsIgnoreCase(msgStatus)) {
            // ...and once Safaricom does reach them, they were never Airtel: stop routing them there.
            airetelService.forgetOnSafaricomDelivery(msisdn);
        }
    }
}
