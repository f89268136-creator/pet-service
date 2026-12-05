package com.pet.mq;

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 缓存失效补偿消息生产者。
 *
 * <p>消息先进入延迟队列，由队列 TTL 到期后经死信机制转入工作队列，再由消费者执行删除，
 * 因此补偿是「延迟后重试」而不是原地重试。这样做有两个实际好处：
 * 一是给数据库事务与并发读的缓存回填留出收敛时间，
 * 二是避免 Redis 抖动期间立刻重试、把失败次数白白烧掉。</p>
 */
@Component
@Slf4j
public class CacheEvictRetryProducer {

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Value("${pet.cache.evict.rabbit.exchange}")
    private String exchange;

    @Value("${pet.cache.evict.rabbit.retry-routing-key}")
    private String retryRoutingKey;

    /**
     * 投递补偿消息，异常向上抛出，由调用方决定是转死信还是放弃。
     *
     * @throws AmqpException broker 不可用或投递被拒绝
     */
    public void submit(CacheEvictMessage message) {
        rabbitTemplate.convertAndSend(exchange, retryRoutingKey, message);
        log.info("缓存失效补偿消息已投递，target={}，byPrefix={}，attempt={}",
                message.getTarget(), message.isByPrefix(), message.getAttempt());
    }

    /**
     * 写链路使用的投递方式：投递失败只记错误日志，不向上抛。
     *
     * <p>缓存失效补偿是尽力而为的旁路动作，不能因为 broker 不可用就把
     * 后台上架、改价这类写请求一并失败掉；此时脏数据窗口退化为 TTL。</p>
     */
    public void submitQuietly(CacheEvictMessage message) {
        try {
            submit(message);
        } catch (Exception e) {
            log.error("缓存失效补偿消息投递失败，target={}，byPrefix={}，改由 TTL 过期兜底：{}",
                    message.getTarget(), message.isByPrefix(), e.getMessage());
        }
    }
}
