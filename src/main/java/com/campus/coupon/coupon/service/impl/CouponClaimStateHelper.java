package com.campus.coupon.coupon.service.impl;

import com.campus.coupon.coupon.constant.CouponRedisKeys;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 领券异步链路共享状态与 Redis 补偿工具，统一收口状态更新与异常回滚逻辑。
 */
@Slf4j
@Component
public class CouponClaimStateHelper {
    private static final Duration CLAIM_STATUS_TTL = Duration.ofHours(24);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public void markClaimStatus(String couponNo, String status) {
        try {
            stringRedisTemplate.opsForValue().set(
                    CouponRedisKeys.claimStatusKey(couponNo),
                    status,
                    CLAIM_STATUS_TTL
            );
        } catch (Exception e) {
            log.error("更新Redis领券状态失败：couponNo={}, status={}", couponNo, status, e);
        }
    }

    public String getClaimStatus(String couponNo) {
        try {
            return stringRedisTemplate.opsForValue().get(CouponRedisKeys.claimStatusKey(couponNo));
        } catch (Exception e) {
            log.warn("读取Redis领券状态失败，准备回退查库：couponNo={}", couponNo, e);
            return null;
        }
    }

    /**
     * 仅回滚 Redis 预扣库存。
     * 适用于数据库中已存在该用户的有效券记录，但本次请求仍多扣了一次 Redis 库存的场景。
     */
    public void rollbackRedisStockOnly(Long templateId, Long userId, String reason) {
        try {
            stringRedisTemplate.opsForValue().increment(CouponRedisKeys.stockKey(templateId));
            log.warn("{}，已回滚Redis库存：userId={}, templateId={}",
                    reason, userId, templateId);
        } catch (Exception rollbackEx) {
            log.error("{}且Redis库存回滚失败，需人工核对：userId={}, templateId={}",
                    reason, userId, templateId, rollbackEx);
        }
    }

    /**
     * 仅移除防重集合里的用户标记。
     * 适用于数据库校验真实库存已满导致落库被拒绝的场景，避免错误抬高 Redis 库存。
     */
    public void removeClaimedUserOnly(Long templateId, Long userId, String reason) {
        boolean removed = removeClaimedUser(templateId, userId, reason);
        if (removed) {
            log.warn("{}，已清理用户防重标记：userId={}, templateId={}",
                    reason, userId, templateId);
        }
    }

    /**
     * 完整回滚 Redis 预扣库存与用户防重标记。
     * 适用于本次领券未成功落库（MQ 投递失败、死信放弃、同步落库失败）需要释放名额的场景。
     */
    public void rollbackRedisClaim(Long templateId, Long userId, String reason) {
        boolean stockRolledBack = false;
        try {
            stringRedisTemplate.opsForValue().increment(CouponRedisKeys.stockKey(templateId));
            stockRolledBack = true;
        } catch (Exception rollbackEx) {
            log.error("{}且Redis库存回滚失败，需人工核对：userId={}, templateId={}",
                    reason, userId, templateId, rollbackEx);
        }

        boolean removed = removeClaimedUser(templateId, userId, reason);
        if (stockRolledBack && removed) {
            log.warn("{}，已回滚Redis库存与防重标记：userId={}, templateId={}",
                    reason, userId, templateId);
        }
    }

    private boolean removeClaimedUser(Long templateId, Long userId, String reason) {
        try {
            stringRedisTemplate.opsForSet().remove(
                    CouponRedisKeys.claimedUsersKey(templateId),
                    String.valueOf(userId)
            );
            return true;
        } catch (Exception rollbackEx) {
            log.error("{}且Redis防重标记回滚失败，需人工核对：userId={}, templateId={}",
                    reason, userId, templateId, rollbackEx);
            return false;
        }
    }
}
