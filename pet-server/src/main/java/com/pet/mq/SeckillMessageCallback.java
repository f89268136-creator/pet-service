package com.pet.mq;

import com.pet.dto.SeckillOrderMessage;
import com.pet.service.SeckillService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * 秒杀消息的投递兜底回调。
 *
 * <p>发布确认（confirm）拿不到 broker 的 ack，或消息被退回（return）时，
 * Redis 预扣的库存无法进入数据库，这里负责把预扣回滚掉，避免库存被静默吞掉。</p>
 *
 * <p>两条回调不会同时触发失败：路由不到队列时 broker 先 basic.return 再 basic.ack，
 * 因此 confirm 侧看到的是 ack 成功，回滚只会在 return 侧发生一次。</p>
 */
@Component
@Slf4j
public class SeckillMessageCallback implements RabbitTemplate.ConfirmCallback, RabbitTemplate.ReturnsCallback {

    private final RabbitTemplate rabbitTemplate;

    private final SeckillService seckillService;

    public SeckillMessageCallback(RabbitTemplate rabbitTemplate, SeckillService seckillService) {
        this.rabbitTemplate = rabbitTemplate;
        this.seckillService = seckillService;
        rabbitTemplate.setConfirmCallback(this);
        rabbitTemplate.setReturnsCallback(this);
    }

    @Override
    public void confirm(CorrelationData correlationData, boolean ack, String cause) {
        if (ack) {
            return;
        }
        String orderNo = correlationData == null ? "unknown" : correlationData.getId();
        log.error("秒杀消息未被 broker 确认，回滚 Redis 预扣，orderNo={}，cause={}", orderNo, cause);
        if (correlationData instanceof SeckillCorrelationData) {
            SeckillCorrelationData data = (SeckillCorrelationData) correlationData;
            seckillService.restoreReservation(data.getActivityId(), data.getUserId());
        }
    }

    @Override
    public void returnedMessage(ReturnedMessage returned) {
        log.error("秒杀消息无法路由到队列，回滚 Redis 预扣，replyCode={}，replyText={}，exchange={}，routingKey={}",
                returned.getReplyCode(), returned.getReplyText(),
                returned.getExchange(), returned.getRoutingKey());
        try {
            Object payload = rabbitTemplate.getMessageConverter().fromMessage(returned.getMessage());
            if (payload instanceof SeckillOrderMessage) {
                SeckillOrderMessage message = (SeckillOrderMessage) payload;
                seckillService.restoreReservation(message.getActivityId(), message.getUserId());
            }
        } catch (Exception e) {
            log.error("秒杀退回消息解析失败，需人工核对库存", e);
        }
    }
}
