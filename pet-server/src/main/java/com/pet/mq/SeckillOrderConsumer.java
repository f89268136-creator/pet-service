package com.pet.mq;

import com.pet.dto.SeckillOrderMessage;
import com.pet.service.SeckillService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 秒杀订单消费者。
 *
 * <p>异步落库并扣减数据库库存。落库失败时先回滚 Redis 预扣再拒绝消息；
 * 字段不完整时，能定位到 activityId/userId 的先归还预扣再拒绝，无法定位的仅记录日志。
 * 两种情况都由主队列的死信配置转入死信队列，避免消息被静默丢弃或反复消费。</p>
 */
@Component
@Slf4j
public class SeckillOrderConsumer {

    @Autowired
    private SeckillService seckillService;

    @RabbitListener(queues = "${pet.seckill.rabbit.queue}")
    public void onMessage(SeckillOrderMessage message) {
        if (!isComplete(message)) {
            log.error("秒杀消息字段不完整，拒绝并转入死信队列，message={}", message);
            if (canLocateReservation(message)) {
                // activityId 与 userId 齐全即可定位这份预扣，先归还再拒绝，
                // 否则库存会被永久占用（少卖）。回滚本身幂等，未扣过时不会凭空加库存。
                seckillService.restoreReservation(message.getActivityId(), message.getUserId());
            } else {
                log.error("缺少 activityId 或 userId，无法定位 Redis 预扣，需人工核对，message={}", message);
            }
            // 不能直接 return：正常返回等于 ack，消息会被静默丢弃。
            throw new AmqpRejectAndDontRequeueException("秒杀消息字段不完整：" + message);
        }
        try {
            seckillService.persistOrder(message.getOrderNo(), message.getActivityId(),
                    message.getUserId(), message.getAmount(), toTime(message.getCreateTime()));
        } catch (Exception e) {
            log.error("秒杀订单落库失败，回滚 Redis 预扣，orderNo={}", message.getOrderNo(), e);
            seckillService.restoreReservation(message.getActivityId(), message.getUserId());
            throw new AmqpRejectAndDontRequeueException("秒杀订单落库失败", e);
        }
    }

    /**
     * 落库必须齐全的三个字段。
     *
     * <p>amount 不在此列：金额为空时 activityId/userId 仍可定位预扣，走正常失败分支
     * 即可归还；把它算作"字段不完整"只会让失败原因更难懂。</p>
     */
    private boolean isComplete(SeckillOrderMessage message) {
        return message != null
                && message.getOrderNo() != null && !message.getOrderNo().trim().isEmpty()
                && message.getActivityId() != null
                && message.getUserId() != null;
    }

    /**
     * 能否定位到这条消息对应的 Redis 预扣。activityId 与 userId 缺一不可，
     * orderNo 为空不影响归还（回滚按 activityId + userId 定位）。
     */
    private boolean canLocateReservation(SeckillOrderMessage message) {
        return message != null
                && message.getActivityId() != null
                && message.getUserId() != null;
    }

    private LocalDateTime toTime(Long millis) {
        if (millis == null) {
            return LocalDateTime.now();
        }
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }
}