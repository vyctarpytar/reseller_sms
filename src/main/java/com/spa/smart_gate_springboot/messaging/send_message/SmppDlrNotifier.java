package com.spa.smart_gate_springboot.messaging.send_message;

import com.spa.smart_gate_springboot.MQRes.MQConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Tells the SMPP gateway that an SMPP-originated message just got its carrier DLR, so it forwards the
 * client's {@code deliver_sm} receipt now rather than on its next sweep. Best-effort: the gateway's sweep
 * still finds the row if this is lost, so a failure here is logged and never fails the DLR itself.
 */
@Component
@Slf4j
public class SmppDlrNotifier {

    private final MsgMessageQueueArcRepository arcRepo;
    private final RabbitTemplate publisher;

    public SmppDlrNotifier(MsgMessageQueueArcRepository arcRepo,
                           @Qualifier("publisherRabbitTemplate") RabbitTemplate publisher) {
        this.arcRepo = arcRepo;
        this.publisher = publisher;
    }

    public void afterDlr(String msgCode, String msisdn) {
        if (msgCode == null || msisdn == null) {
            return;
        }
        try {
            for (String key : arcRepo.findSmppDedupKeys(msgCode, msisdn)) {
                publisher.send("", MQConfig.SMPP_DLR_READY, MessageBuilder
                        .withBody(key.getBytes(StandardCharsets.UTF_8))
                        .setContentType("text/plain")
                        .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                        .build());
            }
        } catch (Exception e) {
            log.warn("Could not notify SMPP gateway of DLR msgCode={} msisdn={}: {}", msgCode, msisdn, e.getMessage());
        }
    }
}
