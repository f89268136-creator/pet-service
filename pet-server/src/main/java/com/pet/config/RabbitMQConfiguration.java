package com.pet.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 秒杀消息队列配置。
 *
 * <p>直连交换机 + 持久化队列，消息体使用 JSON；主队列挂载死信交换机，
 * 消费失败的消息转入死信队列，避免坏消息反复重投或被静默丢弃。</p>
 */
@Configuration
public class RabbitMQConfiguration {

    @Value("${pet.seckill.rabbit.exchange}")
    private String exchangeName;
    @Value("${pet.seckill.rabbit.queue}")
    private String queueName;
    @Value("${pet.seckill.rabbit.routing-key}")
    private String routingKey;
    @Value("${pet.seckill.rabbit.dead-letter-exchange}")
    private String deadLetterExchangeName;
    @Value("${pet.seckill.rabbit.dead-letter-queue}")
    private String deadLetterQueueName;
    @Value("${pet.seckill.rabbit.dead-letter-routing-key}")
    private String deadLetterRoutingKey;

    @Bean
    public DirectExchange seckillExchange() {
        return new DirectExchange(exchangeName, true, false);
    }

    /**
     * 主队列：声明死信交换机与路由键，消息被拒绝后由 broker 自动转入死信队列。
     */
    @Bean
    public Queue seckillOrderQueue() {
        return QueueBuilder.durable(queueName)
                .deadLetterExchange(deadLetterExchangeName)
                .deadLetterRoutingKey(deadLetterRoutingKey)
                .build();
    }

    @Bean
    public Binding seckillOrderBinding() {
        return BindingBuilder.bind(seckillOrderQueue()).to(seckillExchange()).with(routingKey);
    }

    @Bean
    public DirectExchange seckillDeadLetterExchange() {
        return new DirectExchange(deadLetterExchangeName, true, false);
    }

    @Bean
    public Queue seckillDeadLetterQueue() {
        return QueueBuilder.durable(deadLetterQueueName).build();
    }

    @Bean
    public Binding seckillDeadLetterBinding() {
        return BindingBuilder.bind(seckillDeadLetterQueue())
                .to(seckillDeadLetterExchange())
                .with(deadLetterRoutingKey);
    }

    @Bean
    public MessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
