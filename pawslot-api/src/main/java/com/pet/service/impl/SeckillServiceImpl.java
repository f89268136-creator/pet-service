package com.pet.service.impl;

import com.github.pagehelper.Page;
import com.github.pagehelper.PageHelper;
import com.pet.constant.MessageConstant;
import com.pet.dto.SeckillActivityDTO;
import com.pet.dto.SeckillOrderMessage;
import com.pet.entity.SeckillActivity;
import com.pet.entity.SeckillOrder;
import com.pet.entity.ServicePackage;
import com.pet.exception.BusinessException;
import com.pet.mapper.SeckillActivityMapper;
import com.pet.mapper.SeckillOrderMapper;
import com.pet.mapper.ServicePackageMapper;
import com.pet.mq.SeckillCorrelationData;
import com.pet.result.PageResult;
import com.pet.service.SeckillService;
import com.pet.service.TokenBucketLimiter;
import com.pet.vo.SeckillActivityVO;
import com.pet.vo.SeckillGrabVO;
import com.pet.vo.SeckillOrderVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 服务套餐秒杀业务实现。
 *
 * <p>抢购入口先用 Redis 令牌桶限流；通过 Lua 原子完成“查重 + 扣库存 + 记录用户”后，
 * 将落库消息投递到 RabbitMQ 异步处理，数据库库存与订单由消费者最终写入；
 * 投递失败由发布确认回调回滚预扣，消费失败的消息转入死信队列，
 * 超时未支付的订单由定时任务取消并归还两层库存。</p>
 */
@Service
@Slf4j
public class SeckillServiceImpl implements SeckillService {

    private static final String BUCKET_KEY = "pet:seckill:bucket:global";
    private static final String STOCK_KEY_PREFIX = "pet:seckill:stock:";
    private static final String USERS_KEY_PREFIX = "pet:seckill:users:";
    private static final DateTimeFormatter ORDER_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    /**
     * 返回值：>=0 剩余库存，-1 售罄，-2 重复购买，-3 库存未初始化
     */
    private static final DefaultRedisScript<Long> GRAB_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('sismember', KEYS[2], ARGV[1]) == 1 then return -2 end\n" +
                    "local stock = redis.call('get', KEYS[1])\n" +
                    "if not stock then return -3 end\n" +
                    "if tonumber(stock) <= 0 then return -1 end\n" +
                    "redis.call('decr', KEYS[1])\n" +
                    "redis.call('sadd', KEYS[2], ARGV[1])\n" +
                    "return tonumber(stock) - 1",
            Long.class);

    /**
     * 回滚预扣，幂等：用户仍在本场次的已购集合中才归还库存。
     *
     * <p>返回值：1 实际归还，0 未占用（本来没扣过或已经回滚过）。
     * 以集合成员作为「是否扣过」的凭据，避免重复投递的消息把库存加两次；
     * 库存 key 已过期时只清理集合，不会 incr 出脏 key。</p>
     */
    private static final DefaultRedisScript<Long> RESTORE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('sismember', KEYS[2], ARGV[1]) == 0 then return 0 end\n" +
                    "if redis.call('exists', KEYS[1]) == 1 then redis.call('incr', KEYS[1]) end\n" +
                    "redis.call('srem', KEYS[2], ARGV[1])\n" +
                    "return 1",
            Long.class);

    @Autowired
    private SeckillActivityMapper activityMapper;
    @Autowired
    private SeckillOrderMapper orderMapper;
    @Autowired
    private ServicePackageMapper setmealMapper;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Autowired
    private TokenBucketLimiter tokenBucketLimiter;
    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Value("${pet.seckill.rabbit.exchange}")
    private String exchangeName;
    @Value("${pet.seckill.rabbit.routing-key}")
    private String routingKey;
    @Value("${pet.seckill.rate-limit.capacity:100}")
    private int bucketCapacity;
    @Value("${pet.seckill.rate-limit.permits-per-second:50}")
    private int bucketPermitsPerSecond;

    /**
     * 查询进行中的秒杀活动，并用 Redis 库存覆盖数据库库存展示。
     */
    @Override
    public List<SeckillActivityVO> listActive() {
        List<SeckillActivityVO> list = activityMapper.listActiveVO(LocalDateTime.now());
        for (SeckillActivityVO vo : list) {
            vo.setRemain(getRemain(vo.getId(), vo.getStock()));
        }
        return list;
    }

    /**
     * 查询秒杀活动详情，并补充实时剩余库存。
     */
    @Override
    public SeckillActivityVO detail(Long id) {
        SeckillActivityVO vo = activityMapper.getVOById(id);
        if (vo == null) {
            throw new BusinessException(MessageConstant.SECKILL_NOT_FOUND);
        }
        vo.setRemain(getRemain(id, vo.getStock()));
        return vo;
    }

    /**
     * 抢购秒杀套餐：先经令牌桶限流，再校验活动状态与时间，
     * 通过 Lua 脚本原子完成“查重 + 扣库存 + 记录用户”，
     * 成功则投递 RabbitMQ 异步落库，投递失败时回滚预扣。
     */
    @Override
    public SeckillGrabVO grab(Long activityId, Long userId) {
        if (!tokenBucketLimiter.tryAcquire(BUCKET_KEY, bucketCapacity, bucketPermitsPerSecond)) {
            throw new BusinessException(MessageConstant.SECKILL_RATE_LIMITED);
        }
        SeckillActivity activity = activityMapper.getById(activityId);
        if (activity == null) {
            throw new BusinessException(MessageConstant.SECKILL_NOT_FOUND);
        }
        if (!Integer.valueOf(1).equals(activity.getStatus())) {
            throw new BusinessException(MessageConstant.SECKILL_OFF_SHELF);
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(activity.getBeginTime())) {
            throw new BusinessException(MessageConstant.SECKILL_NOT_STARTED);
        }
        if (now.isAfter(activity.getEndTime())) {
            throw new BusinessException(MessageConstant.SECKILL_ENDED);
        }
        if (orderMapper.getByActivityAndUser(activityId, userId) != null) {
            throw new BusinessException(MessageConstant.SECKILL_LIMIT_REACHED);
        }

        ensureStockCache(activity);

        Long result;
        try {
            result = stringRedisTemplate.execute(GRAB_SCRIPT,
                    Arrays.asList(stockKey(activityId), usersKey(activityId)),
                    String.valueOf(userId));
        } catch (Exception e) {
            log.error("秒杀脚本执行失败，activityId={}，userId={}", activityId, userId, e);
            throw new BusinessException(MessageConstant.SECKILL_UNAVAILABLE);
        }
        if (result == null) {
            throw new BusinessException(MessageConstant.SECKILL_UNAVAILABLE);
        }
        if (result == -1) {
            throw new BusinessException(MessageConstant.SECKILL_SOLD_OUT);
        }
        if (result == -2) {
            throw new BusinessException(MessageConstant.SECKILL_LIMIT_REACHED);
        }
        if (result == -3) {
            throw new BusinessException(MessageConstant.SECKILL_UNAVAILABLE);
        }

        String orderNo = "SK" + now.format(ORDER_TIME)
                + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
        SeckillOrderMessage message = SeckillOrderMessage.builder()
                .orderNo(orderNo)
                .activityId(activityId)
                .userId(userId)
                .amount(activity.getSeckillPrice())
                .createTime(now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
                .build();
        // 发送前自检：此时预扣刚发生、orderNo 与活动上下文都在手上，归还最确定。
        // 若留到消费端才发现，只能靠消息体反推“扣过没有”，反而可能还不回去。
        if (message.getOrderNo() == null || message.getActivityId() == null
                || message.getUserId() == null || message.getAmount() == null) {
            log.error("秒杀消息字段缺失，本地回滚预扣，orderNo={}，activityId={}，userId={}，amount={}",
                    orderNo, activityId, userId, activity.getSeckillPrice());
            restoreReservation(activityId, userId);
            throw new BusinessException(MessageConstant.SECKILL_QUEUE_ERROR);
        }
        SeckillCorrelationData correlationData = new SeckillCorrelationData(orderNo, activityId, userId);
        try {
            rabbitTemplate.convertAndSend(exchangeName, routingKey, message, correlationData);
        } catch (Exception e) {
            log.error("秒杀消息投递失败，回滚 Redis 预扣库存，orderNo={}", orderNo, e);
            restoreReservation(activityId, userId);
            throw new BusinessException(MessageConstant.SECKILL_QUEUE_ERROR);
        }

        return SeckillGrabVO.builder()
                .orderNo(orderNo)
                .status(0)
                .statusText("排队中，请稍后刷新")
                .build();
    }

    /**
     * 查询秒杀订单，仅订单所属用户可见。
     */
    @Override
    public SeckillOrderVO getOrder(String orderNo, Long userId) {
        SeckillOrder order = orderMapper.getByOrderNo(orderNo);
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(MessageConstant.SECKILL_ORDER_NOT_FOUND);
        }
        SeckillOrderVO vo = orderMapper.getVOByOrderNo(orderNo);
        vo.setStatusText(statusText(order.getStatus()));
        return vo;
    }

    /**
     * 分页查询当前用户的秒杀订单。
     */
    @Override
    public PageResult pageMyOrders(int page, int pageSize, Integer status, Long userId) {
        PageHelper.startPage(page <= 0 ? 1 : page, pageSize <= 0 ? 10 : pageSize);
        Page<SeckillOrderVO> result = (Page<SeckillOrderVO>) orderMapper.listByUser(userId);
        result.forEach(vo -> vo.setStatusText(statusText(vo.getStatus())));
        return new PageResult(result.getTotal(), result.getResult());
    }

    /**
     * 模拟支付秒杀订单，仅订单所属用户可支付。
     */
    @Override
    public void pay(String orderNo, Long userId) {
        SeckillOrder order = orderMapper.getByOrderNo(orderNo);
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(MessageConstant.SECKILL_ORDER_NOT_FOUND);
        }
        if (orderMapper.pay(orderNo, LocalDateTime.now()) == 0) {
            throw new BusinessException(MessageConstant.SECKILL_ORDER_STATUS_ERROR);
        }
    }

    /**
     * 管理端分页查询秒杀活动。
     */
    @Override
    public PageResult pageActivities(int page, int pageSize, Integer status, String keyword) {
        PageHelper.startPage(page <= 0 ? 1 : page, pageSize <= 0 ? 10 : pageSize);
        Page<SeckillActivityVO> result = (Page<SeckillActivityVO>) activityMapper.pageVO(status, keyword);
        result.forEach(vo -> vo.setRemain(getRemain(vo.getId(), vo.getStock())));
        return new PageResult(result.getTotal(), result.getResult());
    }

    /**
     * 新建秒杀活动并预热 Redis 库存缓存。
     */
    @Override
    @Transactional
    public SeckillActivityVO create(SeckillActivityDTO dto) {
        if (dto.getName() == null || dto.getName().trim().isEmpty() || dto.getSetmealId() == null
                || dto.getSeckillPrice() == null || dto.getStock() == null || dto.getStock() <= 0
                || dto.getBeginTime() == null || dto.getEndTime() == null
                || !dto.getEndTime().isAfter(dto.getBeginTime())) {
            throw new BusinessException(MessageConstant.SECKILL_PARAM_INVALID);
        }
        ServicePackage setmeal = setmealMapper.getById(dto.getSetmealId());
        if (setmeal == null) {
            throw new BusinessException(MessageConstant.PACKAGE_NOT_FOUND);
        }
        LocalDateTime now = LocalDateTime.now();
        SeckillActivity activity = SeckillActivity.builder()
                .name(dto.getName().trim())
                .setmealId(dto.getSetmealId())
                .seckillPrice(dto.getSeckillPrice())
                .stock(dto.getStock())
                .limitPerUser(dto.getLimitPerUser() == null ? 1 : dto.getLimitPerUser())
                .beginTime(dto.getBeginTime())
                .endTime(dto.getEndTime())
                .status(1)
                .createTime(now)
                .updateTime(now)
                .build();
        activityMapper.insert(activity);
        preloadStock(activity);
        return activityMapper.getVOById(activity.getId());
    }

    /**
     * 启用或停用秒杀活动；停用时清理库存缓存。
     */
    @Override
    public void updateStatus(Long id, Integer status) {
        if (activityMapper.updateStatus(id, status, LocalDateTime.now()) == 0) {
            throw new BusinessException(MessageConstant.SECKILL_NOT_FOUND);
        }
        if (Integer.valueOf(0).equals(status)) {
            deleteQuietly(stockKey(id));
        }
    }

    /**
     * 管理端分页查询全部秒杀订单。
     */
    @Override
    public PageResult pageAllOrders(int page, int pageSize, Integer status, String keyword) {
        PageHelper.startPage(page <= 0 ? 1 : page, pageSize <= 0 ? 10 : pageSize);
        Page<SeckillOrderVO> result = (Page<SeckillOrderVO>) orderMapper.pageQuery(status, keyword);
        result.forEach(vo -> vo.setStatusText(statusText(vo.getStatus())));
        return new PageResult(result.getTotal(), result.getResult());
    }

    /**
     * 根据核销码核销秒杀订单。
     */
    @Override
    public void verify(String verifyCode) {
        if (verifyCode == null || verifyCode.trim().isEmpty()
                || orderMapper.verify(verifyCode.trim(), LocalDateTime.now()) == 0) {
            throw new BusinessException(MessageConstant.SECKILL_ORDER_STATUS_ERROR);
        }
    }

    /**
     * 消费 MQ 消息后落库：扣减数据库库存并写入秒杀订单，订单号已存在时直接幂等返回。
     */
    @Override
    @Transactional
    public void persistOrder(String orderNo, Long activityId, Long userId,
                             BigDecimal amount, LocalDateTime createTime) {
        if (orderMapper.getByOrderNo(orderNo) != null) {
            return;
        }
        if (activityMapper.decrementStock(activityId) == 0) {
            throw new IllegalStateException("数据库库存不足，activityId=" + activityId);
        }
        SeckillOrder order = SeckillOrder.builder()
                .orderNo(orderNo)
                .activityId(activityId)
                .userId(userId)
                .amount(amount)
                .status(0)
                .verifyCode(generateVerifyCode())
                .createTime(createTime == null ? LocalDateTime.now() : createTime)
                .build();
        orderMapper.insert(order);
        log.info("秒杀订单落库成功，orderNo={}", orderNo);
    }

    /**
     * 回滚 Redis 预扣：归还库存并移除用户抢购标记，可重复调用。
     */
    @Override
    public void restoreReservation(Long activityId, Long userId) {
        if (activityId == null || userId == null) {
            // 参数不全时拼出的 key 是脏 key，直接跳过，交由调用方记录人工补偿
            log.warn("秒杀预扣回滚参数不完整，跳过，activityId={}，userId={}", activityId, userId);
            return;
        }
        try {
            Long restored = stringRedisTemplate.execute(RESTORE_SCRIPT,
                    Arrays.asList(stockKey(activityId), usersKey(activityId)),
                    String.valueOf(userId));
            if (restored != null && restored == 0L) {
                log.warn("秒杀预扣不存在或已回滚，跳过，activityId={}，userId={}", activityId, userId);
            }
        } catch (Exception e) {
            log.error("秒杀库存回滚失败，activityId={}，userId={}", activityId, userId, e);
        }
    }

    /**
     * 取消超时未支付的秒杀订单，仅归还数据库库存。
     *
     * <p>Redis 库存的归还需在事务提交后由调用方执行，避免事务回滚导致缓存与数据库不一致。</p>
     *
     * @return 是否真正取消了订单，状态已被他人变更时返回 false
     */
    @Override
    @Transactional
    public boolean timeoutCancelOrder(SeckillOrder order) {
        if (order == null || order.getOrderNo() == null) {
            return false;
        }
        if (orderMapper.cancelTimeout(order.getOrderNo()) == 0) {
            return false;
        }
        activityMapper.restoreStock(order.getActivityId());
        log.info("秒杀订单超时取消，orderNo={}，activityId={}", order.getOrderNo(), order.getActivityId());
        return true;
    }

    private void ensureStockCache(SeckillActivity activity) {
        try {
            Boolean exists = stringRedisTemplate.hasKey(stockKey(activity.getId()));
            if (!Boolean.TRUE.equals(exists)) {
                preloadStock(activity);
            }
        } catch (Exception e) {
            log.error("秒杀库存缓存初始化失败，activityId={}", activity.getId(), e);
            throw new BusinessException(MessageConstant.SECKILL_UNAVAILABLE);
        }
    }

    private void preloadStock(SeckillActivity activity) {
        long ttl = Duration.between(LocalDateTime.now(), activity.getEndTime()).getSeconds() + 86400;
        if (ttl < 60) {
            ttl = 60;
        }
        stringRedisTemplate.opsForValue()
                .setIfAbsent(stockKey(activity.getId()), String.valueOf(activity.getStock()), Duration.ofSeconds(ttl));
    }

    private Integer getRemain(Long activityId, Integer fallback) {
        try {
            String value = stringRedisTemplate.opsForValue().get(stockKey(activityId));
            return value == null ? fallback : Integer.parseInt(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    private void deleteQuietly(String key) {
        try {
            stringRedisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("删除秒杀缓存失败，key={}：{}", key, e.getMessage());
        }
    }

    private String stockKey(Long activityId) {
        return STOCK_KEY_PREFIX + activityId;
    }

    private String usersKey(Long activityId) {
        return USERS_KEY_PREFIX + activityId;
    }

    private String generateVerifyCode() {
        return String.format("%08d", ThreadLocalRandom.current().nextInt(100000000));
    }

    private String statusText(Integer status) {
        if (Integer.valueOf(0).equals(status)) {
            return "待支付";
        }
        if (Integer.valueOf(1).equals(status)) {
            return "待使用";
        }
        if (Integer.valueOf(2).equals(status)) {
            return "已使用";
        }
        if (Integer.valueOf(3).equals(status)) {
            return "已取消";
        }
        return "未知状态";
    }
}