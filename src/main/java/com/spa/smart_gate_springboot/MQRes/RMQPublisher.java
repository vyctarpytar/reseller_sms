package com.spa.smart_gate_springboot.MQRes;

import com.spa.smart_gate_springboot.messaging.send_message.MsgQueue;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.util.TextUtils;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The one way this app publishes to RabbitMQ.
 *
 * <ul>
 *   <li><b>Declared once, not per message.</b> The exchange/queue/binding used to be re-declared on every
 *       publish — three synchronous broker round trips per SMS. They are now declared the first time a
 *       queue is used on a connection; the cache is cleared whenever the connection is re-created, so a
 *       broker restart re-declares them.</li>
 *   <li><b>Confirmed.</b> Every publish waits for the broker's publisher confirm and throws if it does not
 *       arrive ({@code rabbitmq.publish.confirm-timeout-ms}). A send that returns normally is durably on
 *       the queue; one the broker dropped (memory/disk alarm, crash) surfaces as an exception instead of a
 *       200 "success" for a message that never existed.</li>
 *   <li><b>Own connection.</b> {@code publisherRabbitTemplate} publishes on a separate connection from the
 *       consumers, so a broker flow-control block on publishers can't also stall consumer acks — the
 *       deadlock where the queue can't drain and the alarm never clears.</li>
 * </ul>
 * Use {@link #publishAllToOutQueue} for fan-outs: it waits for ONE confirm for the whole batch.
 */
@Service
@Slf4j
public class RMQPublisher {

    private final RabbitAdmin rabbitAdmin;
    private final RabbitTemplate publisherTemplate;
    private final Set<String> declaredQueues = ConcurrentHashMap.newKeySet();

    @Value("${rabbitmq.exchange.name}")
    private String XEXCHANGE;
    @Value("${rabbitmq.exchange.name}")
    private String XEXCHANGE_KEY;
    @Value("${rabbitmq.publish.confirm-timeout-ms:10000}")
    private long confirmTimeoutMs;

    public RMQPublisher(RabbitAdmin rabbitAdmin,
                        @Qualifier("publisherRabbitTemplate") RabbitTemplate publisherTemplate,
                        ConnectionFactory connectionFactory) {
        this.rabbitAdmin = rabbitAdmin;
        this.publisherTemplate = publisherTemplate;
        // A new connection means a possibly restarted broker: declare again on next use.
        connectionFactory.addConnectionListener(connection -> declaredQueues.clear());
        if (connectionFactory.getPublisherConnectionFactory() != null) {
            connectionFactory.getPublisherConnectionFactory().addConnectionListener(connection -> declaredQueues.clear());
        }
    }

    /** Publish one message and wait for the broker to confirm it. Throws if it isn't confirmed. */
    public <T> void publishToOutQueue(T response, String outQueue) {
        publishAllToOutQueue(List.of(response), outQueue);
    }

    /**
     * Publish many messages to one queue on one channel and wait for a single confirm covering all of
     * them. Throws if any is not confirmed — the caller must treat the whole batch as not sent.
     */
    public <T> void publishAllToOutQueue(Collection<T> payloads, String outQueue) {
        if (payloads == null || payloads.isEmpty()) return;

        // Idempotency safety net: stamp a stable dedup key on every SMS payload as it's published, so a
        // RabbitMQ redelivery is deduped by the consumer's unique-key insert (no double-debit/send). This
        // is the one chokepoint all SMS sends funnel through (web, API, retry cron), so a missing key
        // here can't slip a send through unkeyed. Callers that want client-level idempotency (e.g. the
        // API path keying off the client's msgExternalId) set it before publishing; we never overwrite.
        for (T payload : payloads) {
            if (payload instanceof MsgQueue mq && TextUtils.isEmpty(mq.getMsgDedupKey())) {
                mq.setMsgDedupKey(java.util.UUID.randomUUID().toString());
            }
        }

        String mqExchange = outQueue + "_" + XEXCHANGE;
        String mqKey = outQueue + "_" + XEXCHANGE_KEY;
        ensureDeclared(outQueue, mqExchange, mqKey);

        publisherTemplate.invoke(ops -> {
            for (T payload : payloads) {
                ops.convertAndSend(mqExchange, mqKey, payload);
            }
            ops.waitForConfirmsOrDie(confirmTimeoutMs);
            return null;
        });
    }

    private void ensureDeclared(String outQueue, String mqExchange, String mqKey) {
        if (declaredQueues.contains(outQueue)) return;
        DirectExchange exchange = new DirectExchange(mqExchange);
        rabbitAdmin.declareExchange(exchange);
        Queue queue = new Queue(outQueue, true, false, false);
        rabbitAdmin.declareQueue(queue);
        rabbitAdmin.declareBinding(BindingBuilder.bind(queue).to(exchange).with(mqKey));
        declaredQueues.add(outQueue);
    }
}
