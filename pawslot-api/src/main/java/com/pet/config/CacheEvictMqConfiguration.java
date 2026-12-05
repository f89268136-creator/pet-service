package com.pet.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 缓存失效补偿队列配置。
 *
 * <p>延迟复用 broker 自身的 TTL + 死信能力，不引入额外的延迟插件：
 * 消息先投到 retry 队列且没有消费者，靠队列级 x-message-ttl 到期后
 * 由死信交换机转投 work 队列，消费者才真正执行删除。</p>
 *
 * <p>三个队列各司其职：</p>
 * <ul>
 *   <li>retry：只做延迟，无机消费者，到期转 work；</li>
 *   <li>work：消费者执行删除，失败重投 retry，超限转死信；</li>
 *   <li>dlq：重试耗尽的消息留档，供告警与人工核对。</li>
 * </ul>
 */
@Configuration
public class CacheEvictMqConfiguration {

    @Value("${pet.cache.evict.rabbit.exchange}")
    private String exchangeName;
    @Value("${pet.cache.evict.rabbit.retry-queue}")
    private String retryQueueName;
    @Value("${pet.cache.evict.rabbit.retry-routing-key}")
    private String retryRoutingKey;
    @Value("${pet.cache.evict.rabbit.work-queue}")
    private String workQueueName;
    @Value("${pet.cache.evict.rabbit.work-routing-key}")
    private String workRoutingKey;
    @Value("${pet.cache.evict.rabbit.delay-millis}")
    private int delayMillis;
    @Value("${pet.cache.evict.rabbit.dead-letter-exchange}")
    private String deadLetterExchangeName;
    @Value("${pet.cache.evict.rabbit.dead-letter-queue}")
    private String deadLetterQueueName;
    @Value("${pet.cache.evict.rabbit.dead-letter-routing-key}")
    private String deadLetterRoutingKey;

    @Bean
    public DirectExchange cacheEvictExchange() {
        return new DirectExchange(exchangeName, true, false);
    }

    /**
     * 延迟队列：不设消费者，消息在此静置到 TTL 到期后由 broker 转投 work 队列。
     */
    @Bean
    public Queue cacheEvictRetryQueue() {
        return QueueBuilder.durable(retryQueueName)
                .ttl(delayMillis)
                .deadLetterExchange(exchangeName)
                .deadLetterRoutingKey(workRoutingKey)
                .build();
    }

    @Bean
    public Binding cacheEvictRetryBinding() {
        return BindingBuilder.bind(cacheEvictRetryQueue()).to(cacheEvictExchange()).with(retryRoutingKey);
    }

    /**
     * 工作队列：消费失败或超过重试上限后转死信，不再重回本队列。
     */
    @Bean
    public Queue cacheEvictWorkQueue() {
        return QueueBuilder.durable(workQueueName)
                .deadLetterExchange(deadLetterExchangeName)
                .deadLetterRoutingKey(deadLetterRoutingKey)
                .build();
    }

    @Bean
    public Binding cacheEvictWorkBinding() {
        return BindingBuilder.bind(cacheEvictWorkQueue()).to(cacheEvictExchange()).with(workRoutingKey);
    }

    @Bean
    public DirectExchange cacheEvictDeadLetterExchange() {
        return new DirectExchange(deadLetterExchangeName, true, false);
    }

    @Bean
    public Queue cacheEvictDeadLetterQueue() {
        return QueueBuilder.durable(deadLetterQueueName).build();
    }

    @Bean
    public Binding cacheEvictDeadLetterBinding() {
        return BindingBuilder.bind(cacheEvictDeadLetterQueue())
                .to(cacheEvictDeadLetterExchange())
                .with(deadLetterRoutingKey);
    }
}
