package com.pet.mq;

import org.springframework.amqp.rabbit.connection.CorrelationData;

/**
 * 秒杀消息的发布确认上下文。
 *
 * <p>在订单号之外额外携带活动与用户标识，broker 返回 nack 时可直接据此回滚预扣库存。</p>
 */
public class SeckillCorrelationData extends CorrelationData {

    private final Long activityId;

    private final Long userId;

    public SeckillCorrelationData(String orderNo, Long activityId, Long userId) {
        super(orderNo);
        this.activityId = activityId;
        this.userId = userId;
    }

    public Long getActivityId() {
        return activityId;
    }

    public Long getUserId() {
        return userId;
    }
}
