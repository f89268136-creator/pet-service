package com.pet.task;

import com.pet.entity.SeckillOrder;
import com.pet.mapper.SeckillOrderMapper;
import com.pet.service.SeckillService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 秒杀订单超时处理定时任务。
 *
 * <p>每分钟扫描一次超过约定时长仍未支付的秒杀订单，取消订单并归还库存。
 * 数据库库存在事务内归还，Redis 库存在事务提交后归还，避免事务回滚造成缓存与数据库不一致。</p>
 */
@Component
@Slf4j
public class SeckillTimeoutTask {

    @Autowired
    private SeckillOrderMapper orderMapper;
    @Autowired
    private SeckillService seckillService;

    @Value("${pet.seckill.timeout.minutes:30}")
    private int timeoutMinutes;

    @Value("${pet.seckill.timeout.batch-size:200}")
    private int batchSize;

    /**
     * 扫描并逐单取消超时未支付订单。
     */
    @Scheduled(cron = "0 * * * * ?")
    public void cancelTimeoutOrders() {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(timeoutMinutes);
        List<SeckillOrder> orders = orderMapper.listTimeoutUnpaid(deadline, batchSize);
        if (orders == null || orders.isEmpty()) {
            return;
        }
        int cancelled = 0;
        for (SeckillOrder order : orders) {
            try {
                if (seckillService.timeoutCancelOrder(order)) {
                    seckillService.restoreReservation(order.getActivityId(), order.getUserId());
                    cancelled++;
                }
            } catch (Exception e) {
                log.error("秒杀订单超时取消失败，orderNo={}", order.getOrderNo(), e);
            }
        }
        log.info("秒杀超时订单处理完成，扫描 {} 单，实际取消 {} 单", orders.size(), cancelled);
    }
}
