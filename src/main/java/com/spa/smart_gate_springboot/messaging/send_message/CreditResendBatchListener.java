package com.spa.smart_gate_springboot.messaging.send_message;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.spa.smart_gate_springboot.MQRes.MQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Sends the top-up resend's batches. Several consumers ({@code sms.credit-resend.listener.*}) each take
 * one batch and send it in one carrier request, so batches go out in parallel.
 *
 * <p>Same contract as {@link MQReceiverSynq}: ack exactly once on the consumer thread, never requeue. The
 * units were debited before publishing, so a failed send must become an ERROR row (the retry cron re-sends
 * those without debiting) — a requeue could send twice. Only arcs still PENDING_PROCESSING are sent, so a
 * redelivered batch skips what already went out.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CreditResendBatchListener {

    private final ObjectMapper objectMapper;
    private final MsgMessageQueueArcRepository arcRepository;
    private final SmsDispatchService smsDispatchService;

    @RabbitListener(queues = MQConfig.CREDIT_RESEND_BATCH, containerFactory = "creditResendListenerContainerFactory")
    public void consume(Channel channel, Message message) {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        try {
            CreditResendBatch batch = objectMapper.readValue(message.getBody(), CreditResendBatch.class);
            if (batch.getArcIds() == null || batch.getArcIds().isEmpty()) {
                return;
            }
            List<MsgMessageQueueArc> arcs = arcRepository.findAllById(batch.getArcIds()).stream()
                    .filter(a -> "PENDING_PROCESSING".equals(a.getMsgStatus()))
                    .toList();
            if (arcs.size() < batch.getArcIds().size()) {
                log.info("[CREDIT-RESEND] acc {}: {} of {} arc(s) no longer PENDING_PROCESSING — skipped",
                        batch.getAccId(), batch.getArcIds().size() - arcs.size(), batch.getArcIds().size());
            }
            if (!arcs.isEmpty()) {
                smsDispatchService.dispatchBatch(arcs);
            }
        } catch (Exception e) {
            // dispatchBatch never throws; this is an unreadable payload or a failed read. The arcs stay
            // PENDING_PROCESSING — logged so they can be found.
            log.error("[CREDIT-RESEND] batch delivery {} failed: {}", deliveryTag, e.getMessage(), e);
        } finally {
            try {
                if (channel.isOpen()) {
                    channel.basicAck(deliveryTag, false);
                }
            } catch (Exception e) {
                log.error("[CREDIT-RESEND] ack failed for delivery {}: {}", deliveryTag, e.getMessage());
            }
        }
    }
}
