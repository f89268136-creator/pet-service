package com.pet.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * 缓存原始删除动作。
 *
 * <p>只负责删，不负责重试与降级：异常一律抛给调用方，由上层决定是同步重试、
 * 转投消息队列补偿，还是交给 TTL 兜底。这样 {@link CatalogCacheService}
 * 与缓存失效消费者可以复用同一份删除逻辑，且不会出现「消费者失败后再投消息」的递归。</p>
 *
 * <p>按前缀删除使用 SCAN 游标遍历而非 KEYS：KEYS 是 O(N) 命令会阻塞 Redis 单线程，
 * key 规模一大，删除请求自身就会超时——那反而是缓存失效失败最常见的真实成因。</p>
 */
@Component
@Slf4j
public class CacheEvictor {

    /** 单批 SCAN 建议返回的 key 数量，也是单批删除的上限。 */
    private static final int SCAN_BATCH = 500;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 删除单个 key。
     *
     * @return Redis 实际删除的 key 数量，0 表示 key 本就不存在
     * @throws RuntimeException Redis 不可用或命令超时
     */
    public long deleteKey(String key) {
        Boolean removed = stringRedisTemplate.delete(key);
        return Boolean.TRUE.equals(removed) ? 1 : 0;
    }

    /**
     * 按前缀删除，边遍历边分批删除，避免一次性把大量 key 攒在内存里。
     *
     * @return 累计删除的 key 数量
     * @throws RuntimeException Redis 不可用或命令超时
     */
    public long deleteByPrefix(String prefix) {
        long total = 0;
        Set<String> batch = new HashSet<>(SCAN_BATCH);
        ScanOptions options = ScanOptions.scanOptions()
                .match(prefix + "*")
                .count(SCAN_BATCH)
                .build();

        try (Cursor<String> cursor = stringRedisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() >= SCAN_BATCH) {
                    total += deleteBatch(batch);
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            total += deleteBatch(batch);
        }
        return total;
    }

    private long deleteBatch(Set<String> keys) {
        Long removed = stringRedisTemplate.delete(keys);
        return removed == null ? 0 : removed;
    }
}
