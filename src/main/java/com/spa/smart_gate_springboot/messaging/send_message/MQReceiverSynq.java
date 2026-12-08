package com.spa.smart_gate_springboot.messaging.send_message;


import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.spa.smart_gate_springboot.MQRes.MQConfig;
import com.spa.smart_gate_springboot.utils.GlobalUtils;
import com.spa.smart_gate_springboot.utils.SmsPages;
import com.spa.smart_gate_springboot.utils.UniqueCodeGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.TextUtils;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Component
@RequiredArgsConstructor
@EnableRabbit
@Slf4j
public class MQReceiverSynq {
    private final ObjectMapper objectMapper;
    private final GlobalUtils gu;
    private final SmsDispatchService smsDispatchService;
    /**
     * Account / reseller / creator-email reads for this path. Every message in a bulk send resolves the
     * SAME rows, so these are read through a short-TTL cache rather than re-queried per SMS. Balances are
     * never cached — the debit is a guarded UPDATE against the live row.
     */
    private final SendMetadataCache metadataCache;

    /**
     * Consumes the send queues in batches (up to {@code sms.listener.batch-size}, waiting at most
     * {@code sms.listener.batch-receive-timeout-ms} to fill one). Each message is enriched and priced as
     * before; then the batch is reserved per account in one transaction ({@link SmsDispatchService#reserveBatch})
     * and sent with as few carrier requests as possible ({@link SmsDispatchService#dispatchBatchInline}) —
     * one Safaricom request carries up to 50 SMS instead of one. Every delivery is acked on this thread in
     * the finally block, never requeued: once an arc exists the DB-status retry cron owns it.
     */
    @RabbitListener(queues = {MQConfig.SYNQ_QUEUE,MQConfig.QUEUE}, containerFactory = "smsListenerContainerFactory")
    public void consumeBatch(List<Message> messages, Channel channel) {
        try {
            List<MsgMessageQueueArc> arcs = new ArrayList<>(messages.size());
            for (Message message : messages) {
                try {
                    MsgMessageQueueArc arc = prepare(message);
                    if (arc != null) arcs.add(arc);
                } catch (Exception em) {
                    // Nothing persisted yet and a redelivery would loop on the same bad payload: log, ack.
                    log.error("SMS processing failed for delivery {} (not persisted): {}",
                            message.getMessageProperties().getDeliveryTag(), em.getMessage(), em);
                }
            }
            if (arcs.isEmpty()) return;
            List<MsgMessageQueueArc> reserved = smsDispatchService.reserveBatch(arcs);
            if (!reserved.isEmpty()) {
                smsDispatchService.dispatchBatchInline(reserved);
            }
        } catch (Exception e) {
            log.error("SMS batch of {} failed: {}", messages.size(), e.getMessage(), e);
        } finally {
            for (Message message : messages) {
                ack(channel, message.getMessageProperties().getDeliveryTag());
            }
        }
    }

    /**
     * Build the archive row for a send: copy the payload, stamp the stable idempotency key
     * ({@code msgDedupKey}, set at publish) and a fresh per-attempt carrier id ({@code msgCode}), and
     * fill the reseller/sender fields. {@code msgId} is left null so this is an INSERT; the unique index
     * on {@code msgDedupKey} is what dedupes a redelivery when {@link SmsDispatchService} saves it.
     */
    private MsgMessageQueueArc buildArc(MsgQueue msgQueue, SendMetadataCache.ResellerMeta reseller) {
        MsgMessageQueueArc arc = new MsgMessageQueueArc();
        BeanUtils.copyProperties(msgQueue, arc, gu.getNullPropertyNames(msgQueue));
        arc.setMsgId(null);
        arc.setMsgExternalId(msgQueue.getMsgExternalId());
        arc.setMsgDedupKey(msgQueue.getMsgDedupKey());
        arc.setMsgRetryCount(0);
        arc.setMsgClientDeliveryStatus("PENDING");
        arc.setMsgSenderIdName(msgQueue.getMsgSenderId());
        arc.setMsgResellerId(reseller.rsId());
        arc.setMsgResellerName(reseller.companyName());
        if (arc.getMsgCreatedBy() != null) {
            metadataCache.creatorEmail(arc.getMsgCreatedBy()).ifPresent(arc::setMsgCreatedByEmail);
        }
        arc.setMsgSenderLevel("WEISER");
        arc.setMsgCode(new UniqueCodeGenerator().generateSecureApiKey());
        return arc;
    }


    /**
     * Deserialize, enrich and price one queued message into an (unsaved) archive row; null when there is
     * nothing to send (no text or no recipient).
     */
    private MsgMessageQueueArc prepare(Message message) throws IOException {
        MsgQueue msgQueue = objectMapper.readValue(message.getBody(), MsgQueue.class);
        if (TextUtils.isEmpty(msgQueue.getMsgMessage()) || TextUtils.isEmpty(msgQueue.getMsgSubMobileNo())) {
            return null;
        }
        msgQueue.setMsgExternalId(String.valueOf(msgQueue.getMsgExternalId()));
        msgQueue.setMsgClientDeliveryStatus("PENDING");
        SendMetadataCache.AccountMeta acc = metadataCache.account(msgQueue.getMsgAccId());

        //todo handle transactional to not use stop
        if (!msgQueue.getMsgSenderId().contains("WasteCo_Ltd") && !msgQueue.getMsgSenderId().equalsIgnoreCase("WARETECH")){
            if(!msgQueue.getMsgMessage().contains("STOP*")) {
                msgQueue.setMsgMessage(msgQueue.getMsgMessage() + "\nSTOP*456*9*5#");
            }
        }
        msgQueue.setMsgAccName(acc.accName());

        int no_of_msg = getNoOfMessage(msgQueue);
        // Price comes off the account already resolved above (cached) — never a second read of the row.
        BigDecimal totalCost = costPerSms(acc).multiply(new BigDecimal(no_of_msg));
        msgQueue.setMsgPage(no_of_msg);
        msgQueue.setMsgCostId(totalCost);

        SendMetadataCache.ResellerMeta reseller = metadataCache.reseller(acc.resellerId());
        msgQueue.setMsgResellerId(reseller.rsId());
        msgQueue.setMsgResellerName(reseller.companyName());
        return buildArc(msgQueue, reseller);
    }

    /** Ack a delivery on the consumer thread that owns the Channel — exactly once, never throwing. */
    private void ack(Channel channel, long deliveryTag) {
        try {
            if (channel.isOpen()) {
                channel.basicAck(deliveryTag, false);
            } else {
                // With synchronous processing the container holds this channel open for the whole
                // listener invocation, so this should not happen; if it ever does the broker redelivers.
                log.warn("Channel closed before ack of delivery {} — broker will redeliver", deliveryTag);
            }
        } catch (IOException e) {
            log.error("Failed to ack delivery {}: {}", deliveryTag, e.getMessage());
        }
    }



    /** Per-SMS price for an already-resolved account, defaulting when the account carries none. */
    private BigDecimal costPerSms(SendMetadataCache.AccountMeta acc) {
        BigDecimal _sms_price = acc.smsPrice();
        return _sms_price == null ? new BigDecimal("1.50") : _sms_price;
    }

    /** Billable pages — the single shared rule (SmsPages), so billing matches every other path. */
    private int getNoOfMessage(MsgQueue msgQueue) {
        return SmsPages.of(msgQueue.getMsgMessage());
    }

}


