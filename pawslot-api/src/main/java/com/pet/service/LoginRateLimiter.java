package com.pet.service;

import com.pet.constant.MessageConstant;
import com.pet.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 登录接口限流器。
 *
 * <p>以客户端 IP 为维度维护一个 ZSET 滑动窗口：窗口内每来一次登录请求就写入一个成员，
 * 成员数量达到阈值即拒绝并写入封禁 key。整个"清理过期成员 + 计数 + 写入"在 Lua 中原子完成，
 * 多实例部署下同样有效。Redis 不可用时放行，避免限流组件本身成为登录的单点故障。</p>
 */
@Component
@Slf4j
public class LoginRateLimiter {

    private static final String ATTEMPT_KEY_PREFIX = "pet:login:attempt:";
    private static final String BAN_KEY_PREFIX = "pet:login:ban:";

    /**
     * 返回值：>= 0 表示剩余可用次数，-1 表示本次已超限。
     */
    private static final DefaultRedisScript<Long> SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>(
            "local key = KEYS[1]\n" +
                    "local now = tonumber(ARGV[1])\n" +
                    "local windowStart = tonumber(ARGV[2])\n" +
                    "local limit = tonumber(ARGV[3])\n" +
                    "local member = ARGV[4]\n" +
                    "redis.call('zremrangebyscore', key, '-inf', windowStart)\n" +
                    "local count = redis.call('zcard', key)\n" +
                    "if count >= limit then\n" +
                    "  return -1\n" +
                    "end\n" +
                    "redis.call('zadd', key, now, member)\n" +
                    "redis.call('pexpire', key, tonumber(ARGV[5]))\n" +
                    "return limit - count - 1",
            Long.class);

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Value("${pet.login.rate-limit.enabled:true}")
    private boolean enabled;

    @Value("${pet.login.rate-limit.max-attempts:20}")
    private int maxAttempts;

    @Value("${pet.login.rate-limit.window-seconds:60}")
    private int windowSeconds;

    @Value("${pet.login.rate-limit.ban-seconds:300}")
    private int banSeconds;

    /**
     * 记录一次登录请求，超限时抛出业务异常。
     *
     * @param identity 限流维度，当前为客户端 IP
     */
    public void check(String identity) {
        if (!enabled || !StringUtils.hasText(identity) || maxAttempts <= 0 || windowSeconds <= 0) {
            return;
        }
        String banKey = BAN_KEY_PREFIX + identity;
        try {
            Boolean banned = stringRedisTemplate.hasKey(banKey);
            if (banned != null && banned) {
                throw new BusinessException(MessageConstant.LOGIN_TOO_FREQUENT);
            }
            long now = System.currentTimeMillis();
            long windowStart = now - windowSeconds * 1000L;
            Long scriptResult = stringRedisTemplate.execute(SLIDING_WINDOW_SCRIPT,
                    Collections.singletonList(ATTEMPT_KEY_PREFIX + identity),
                    String.valueOf(now),
                    String.valueOf(windowStart),
                    String.valueOf(maxAttempts),
                    now + ":" + ThreadLocalRandom.current().nextInt(1000000),
                    String.valueOf((windowSeconds + 1L) * 1000L));
            // 脚本返回剩余可用次数，理论上不会为空；为空时按“本次放行”处理
            long remain = Optional.ofNullable(scriptResult).orElse(1L);
            if (remain < 0) {
                if (banSeconds > 0) {
                    stringRedisTemplate.opsForValue().set(banKey, "1", Duration.ofSeconds(banSeconds));
                }
                log.warn("登录请求过于频繁，identity={}，窗口={}s", identity, windowSeconds);
                throw new BusinessException(MessageConstant.LOGIN_TOO_FREQUENT);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("登录限流脚本执行失败，identity={}", identity, e);
            // Redis 异常时不阻断登录
        }
    }

    /**
     * 登录成功后清空窗口，避免正常用户因连续成功登录被误伤。
     *
     * @param identity 限流维度，当前为客户端 IP
     */
    public void reset(String identity) {
        if (!enabled || !StringUtils.hasText(identity)) {
            return;
        }
        try {
            stringRedisTemplate.delete(ATTEMPT_KEY_PREFIX + identity);
        } catch (Exception e) {
            log.warn("清理登录限流窗口失败，identity={}：{}", identity, e.getMessage());
        }
    }
}
