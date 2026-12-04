package com.pet.mq;

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 秒杀死信队列监听器。
 *
 * <p>主队列拒绝的消息（落库失败、字段不完整、消息体无法反序列化）由 broker 转入本队列。
 * 这里用 {@link Message} 原样接收，避免反序列化失败导致「死信再死信」的循环；
 * 只记录完整消息体与 broker 写入的 x-death 死因，供人工核对库存并补单。</p>
 */
@Component
@Slf4j
public class SeckillDeadLetterConsumer {

    @RabbitListener(queues = "${pet.seckill.rabbit.dead-letter-queue}")
    public void onDeadMessage(Message message) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        log.error("秒杀订单进入死信队列，需人工核对库存并补单，messageId={}，死因={}，body={}",
                message.getMessageProperties().getMessageId(), describeDeath(message), body);
    }

    /**
     * 读取 broker 在消息头写入的 x-death，形如 queue / reason / count。
     *
     * <p>reason 取值：rejected（消费端拒绝）、expired（TTL 过期）、maxlen（队列超长）。
     * 本项目只可能产生 rejected；读不到时返回 unknown，不影响主流程。</p>
     */
    private String describeDeath(Message message) {
        Object xDeath = message.getMessageProperties().getHeaders().get("x-death");
        if (!(xDeath instanceof List)) {
            return "unknown";
        }
        StringBuilder sb = new StringBuilder();
        for (Object item : (List<?>) xDeath) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> entry = (Map<?, ?>) item;
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append("queue=").append(entry.get("queue"))
                    .append(",reason=").append(entry.get("reason"))
                    .append(",count=").append(entry.get("count"));
        }
        return sb.length() == 0 ? "unknown" : sb.toString();
    }
}
