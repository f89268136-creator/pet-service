package com.pet.mq;

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 秒杀死信队列监听器。
 *
 * <p>消费者落库失败后消息被拒绝，由主队列的死信配置转入本队列。
 * 这里只记录完整消息体用于告警与人工补偿，不再抛出异常，避免死信再次堆积。</p>
 */
@Component
@Slf4j
public class SeckillDeadLetterConsumer {

    @RabbitListener(queues = "${pet.seckill.rabbit.dead-letter-queue}")
    public void onDeadMessage(Message message) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        log.error("秒杀订单进入死信队列，需人工核对库存并补单，messageId={}，body={}",
                message.getMessageProperties().getMessageId(), body);
    }
}
