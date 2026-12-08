package com.spa.smart_gate_springboot.MQRes;

import com.spa.smart_gate_springboot.messaging.send_message.MsgQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Publishes through the real RMQPublisher wiring (confirms, publisher connection, declare-once) against a
 * local broker. Skipped when no broker is listening on localhost:5672 (CI). Override with RMQ_IT_USER /
 * RMQ_IT_PASS.
 */
class RMQPublisherIT {

    private CachingConnectionFactory cf;
    private RabbitAdmin admin;
    private final String queue = "it.rmqpublisher." + UUID.randomUUID();

    @BeforeEach
    void setUp() {
        assumeTrue(brokerUp(), "no RabbitMQ on localhost:5672");
        cf = new CachingConnectionFactory("localhost", 5672);
        cf.setUsername(System.getenv().getOrDefault("RMQ_IT_USER", "guest"));
        cf.setPassword(System.getenv().getOrDefault("RMQ_IT_PASS", "guest"));
        cf.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.SIMPLE);
        admin = new RabbitAdmin(cf);
    }

    @AfterEach
    void tearDown() {
        if (admin != null) {
            admin.deleteQueue(queue);
            admin.deleteExchange(queue + "_exchange");
        }
        if (cf != null) cf.destroy();
    }

    @Test
    void publishesConfirmedBatchAndStampsDedupKeys() {
        RabbitTemplate template = new RabbitTemplate(cf);
        template.setMessageConverter(new Jackson2JsonMessageConverter());
        template.setUsePublisherConnection(true);
        RMQPublisher publisher = new RMQPublisher(admin, template, cf);
        ReflectionTestUtils.setField(publisher, "XEXCHANGE", "exchange");
        ReflectionTestUtils.setField(publisher, "XEXCHANGE_KEY", "exchange");
        ReflectionTestUtils.setField(publisher, "confirmTimeoutMs", 5000L);

        List<MsgQueue> batch = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            batch.add(MsgQueue.builder().msgMessage("m" + i).msgSubMobileNo("2547000000" + (i % 10)).build());
        }
        publisher.publishAllToOutQueue(batch, queue);
        publisher.publishToOutQueue(MsgQueue.builder().msgMessage("single").build(), queue);

        assertTrue(batch.stream().allMatch(m -> m.getMsgDedupKey() != null), "every SMS gets a dedup key");
        assertEquals(201, admin.getQueueInfo(queue).getMessageCount(), "all published messages are on the queue");
    }

    private static boolean brokerUp() {
        try (Socket ignored = new Socket("localhost", 5672)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
