package com.pet.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 缓存失效补偿消息。
 *
 * <p>只带「删什么」和「试了几次」，不带缓存内容：删除是幂等的，
 * 消息被重复消费或延迟到达只会多触发一次回源，不会把旧值写回缓存。
 * 这也是这类补偿不依赖版本号的原因。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CacheEvictMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 待删除的 key，或按前缀删除时的前缀。 */
    private String target;

    /** true 表示 target 是前缀，需要批量删除。 */
    private boolean byPrefix;

    /** 已失败的次数，0 表示首次补偿，达到上限后转死信队列。 */
    private int attempt;

    /** 写库时间戳，仅用于日志排查「脏数据从哪一次变更来」。 */
    private long eventTime;

    public static CacheEvictMessage of(String target, boolean byPrefix) {
        return new CacheEvictMessage(target, byPrefix, 0, System.currentTimeMillis());
    }
}
