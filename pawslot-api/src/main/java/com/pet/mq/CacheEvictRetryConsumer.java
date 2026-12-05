package com.pet.mq;

import com.pet.service.CacheEvictor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 缓存失效补偿消费者。
 *
 * <p>消息经延迟队列 TTL 到期后到达本队列，执行一次删除：
 * 成功则确认消息；失败且未超过上限，则把 attempt 加一后重新投回延迟队列；
 * 达到上限则抛出拒绝异常，由 broker 转入死信队列，交给告警与人工核对。</p>
 *
 * <p>达上限后不再无限重投，是因为删除失败通常意味着 Redis 整体不可用，
 * 此时无限重试只会在主队列里堆积消息，而读路径本来就已经回源数据库、不存在脏读。</p>
 */
@Component
@Slf4j
public class CacheEvictRetryConsumer {

    /** 单个缓存失效任务的最大尝试次数（含首次补偿）。 */
    private static final int MAX_ATTEMPT = 3;

    @Autowired
    private CacheEvictor cacheEvictor;

    @Autowired
    private CacheEvictRetryProducer producer;

    @RabbitListener(queues = "${pet.cache.evict.rabbit.work-queue}")
    public void onRetry(CacheEvictMessage message) {
        String target = message.getTarget();
        int attempt = message.getAttempt();

        try {
            if (message.isByPrefix()) {
                long removed = cacheEvictor.deleteByPrefix(target);
                log.info("缓存失效补偿成功，prefix={}，删除 {} 个 key，attempt={}", target, removed, attempt);
            } else {
                cacheEvictor.deleteKey(target);
                log.info("缓存失效补偿成功，key={}，attempt={}", target, attempt);
            }
        } catch (Exception e) {
            int next = attempt + 1;
            if (next >= MAX_ATTEMPT) {
                log.error("缓存失效补偿已达上限 {} 次，转入死信队列，target={}：{}",
                        MAX_ATTEMPT, target, e.getMessage());
                throw new AmqpRejectAndDontRequeueException("cache evict retry exhausted", e);
            }
            message.setAttempt(next);
            log.warn("缓存失效补偿第 {} 次失败，重新进入延迟队列，target={}：{}",
                    next, target, e.getMessage());
            try {
                producer.submit(message);
            } catch (Exception publishError) {
                // 连补偿消息都发不出去，说明 broker 侧已异常，直接转死信留档
                log.error("补偿消息重新入队失败，转入死信队列，target={}：{}", target, publishError.getMessage());
                throw new AmqpRejectAndDontRequeueException("cache evict republish failed", publishError);
            }
        }
    }
}
