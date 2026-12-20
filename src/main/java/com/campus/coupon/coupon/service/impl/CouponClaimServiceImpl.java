package com.campus.coupon.coupon.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.common.TraceIdFilter;
import com.campus.coupon.coupon.constant.ClaimStatus;
import com.campus.coupon.coupon.constant.CouponRedisKeys;
import com.campus.coupon.coupon.dto.ClaimRequest;
import com.campus.coupon.coupon.dto.ClaimStatusResponse;
import com.campus.coupon.coupon.entity.UserCoupon;
import com.campus.coupon.coupon.mapper.UserCouponMapper;
import com.campus.coupon.coupon.mq.CouponClaimMessage;
import com.campus.coupon.coupon.mq.CouponClaimProducer;
import com.campus.coupon.coupon.service.CouponClaimService;
import com.campus.coupon.template.dto.TemplateClaimMeta;
import com.campus.coupon.template.entity.CouponTemplate;
import com.campus.coupon.template.mapper.CouponTemplateMapper;
import com.campus.coupon.template.service.CouponTemplateService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

@Slf4j
@Service
public class CouponClaimServiceImpl implements CouponClaimService {
    private static final long MIN_CLAIMED_SET_TTL_SECONDS = 3600L;
    private static final long REPEATED_CLAIM_CODE = -1L;

    @Resource
    private CouponTemplateService couponTemplateService;

    @Resource
    private CouponTemplateMapper couponTemplateMapper;

    @Resource
    private UserCouponMapper userCouponMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private RedisScript<Long> couponDeductScript;

    @Resource
    private TransactionTemplate transactionTemplate;

    @Resource
    private CouponClaimProducer couponClaimProducer;

    @Resource
    private CouponClaimStateHelper claimStateHelper;

    @Value("${app.claim.async-enabled:true}")
    private boolean asyncEnabled = false;

    @Override
    public String claim(ClaimRequest request) {
        TemplateClaimMeta template = couponTemplateService.getClaimMetaByTemplateNo(request.getTemplateNo());
        if (template == null) {
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_FOUND);
        }
        validateTemplateClaimable(template);

        long claimedSetTtlSeconds = resolveClaimedSetTtlSeconds(template.getValidEnd());
        Long result;
        try {
            result = stringRedisTemplate.execute(
                    couponDeductScript,
                    Arrays.asList(
                            CouponRedisKeys.stockKey(template.getId()),
                            CouponRedisKeys.claimedUsersKey(template.getId())
                    ),
                    String.valueOf(request.getUserId()),
                    String.valueOf(claimedSetTtlSeconds)
            );
        } catch (DataAccessException e) {
            log.error("Redis预扣库存失败：templateId={}, userId={}", template.getId(), request.getUserId(), e);
            throw new BusinessException(ErrorCode.REDIS_UNAVAILABLE);
        }

        if (Long.valueOf(REPEATED_CLAIM_CODE).equals(result)) {
            throw new BusinessException(ErrorCode.TEMPLATE_REPEATED_CLAIM);
        }
        if (result == null || result == 0L) {
            throw new BusinessException(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT);
        }

        String couponNo = generateCouponNo();
        LocalDateTime now = LocalDateTime.now();

        if (asyncEnabled) {
            // 先写 PROCESSING 再投递，避免消费者极快落库写完 SUCCESS 后被反向覆盖
            claimStateHelper.markClaimStatus(couponNo, ClaimStatus.PROCESSING);
            CouponClaimMessage message = new CouponClaimMessage(
                    couponNo,
                    template.getId(),
                    template.getTemplateNo(),
                    request.getUserId(),
                    template.getValidEnd(),
                    now,
                    MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY)
            );
            couponClaimProducer.sendClaimMessage(message);
            return couponNo;
        }

        return claimSynchronously(template, request.getUserId(), couponNo, now);
    }

    @Override
    public ClaimStatusResponse getClaimStatus(String couponNo) {
        String redisStatus = claimStateHelper.getClaimStatus(couponNo);
        if (redisStatus != null) {
            return new ClaimStatusResponse(couponNo, redisStatus);
        }

        UserCoupon existing = userCouponMapper.selectOne(new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getCouponNo, couponNo));
        if (existing != null) {
            return new ClaimStatusResponse(couponNo, ClaimStatus.SUCCESS);
        }
        throw new BusinessException(ErrorCode.USER_COUPON_NOT_FOUND);
    }

    @Override
    public boolean isAsyncClaimEnabled() {
        return asyncEnabled;
    }

    private String claimSynchronously(TemplateClaimMeta template, Long userId, String couponNo, LocalDateTime now) {
        try {
            UserCoupon userCoupon = buildUserCoupon(template, userId, couponNo, now);
            transactionTemplate.executeWithoutResult(status -> {
                userCouponMapper.insert(userCoupon);
                int updated = couponTemplateMapper.update(null, new LambdaUpdateWrapper<CouponTemplate>()
                        .eq(CouponTemplate::getTemplateNo, template.getTemplateNo())
                        .apply("issued_quantity < total_quantity")
                        .setIncrBy(CouponTemplate::getIssuedQuantity, 1));
                if (updated != 1) {
                    throw new BusinessException(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT);
                }
            });
            claimStateHelper.markClaimStatus(couponNo, ClaimStatus.SUCCESS);
            return couponNo;
        } catch (DuplicateKeyException e) {
            claimStateHelper.rollbackRedisStockOnly(template.getId(), userId, "用户重复领取");
            throw new BusinessException(ErrorCode.TEMPLATE_REPEATED_CLAIM);
        } catch (BusinessException e) {
            claimStateHelper.rollbackRedisClaim(template.getId(), userId, "数据库库存校验未通过");
            throw e;
        } catch (Exception e) {
            claimStateHelper.rollbackRedisClaim(template.getId(), userId, "领券落库异常");
            throw e;
        }
    }

    private void validateTemplateClaimable(TemplateClaimMeta template) {
        if (!Integer.valueOf(1).equals(template.getStatus())) {
            throw new BusinessException(ErrorCode.TEMPLATE_DISABLED);
        }
        LocalDateTime now = LocalDateTime.now();
        if ((template.getValidStart() != null && now.isBefore(template.getValidStart()))
                || (template.getValidEnd() != null && now.isAfter(template.getValidEnd()))) {
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_ACTIVE);
        }
    }

    private long resolveClaimedSetTtlSeconds(LocalDateTime validEnd) {
        if (validEnd == null) {
            return MIN_CLAIMED_SET_TTL_SECONDS;
        }
        long remainingSeconds = Duration.between(LocalDateTime.now(), validEnd).getSeconds();
        return Math.max(remainingSeconds + MIN_CLAIMED_SET_TTL_SECONDS, MIN_CLAIMED_SET_TTL_SECONDS);
    }

    private UserCoupon buildUserCoupon(TemplateClaimMeta template, Long userId, String couponNo, LocalDateTime now) {
        UserCoupon userCoupon = new UserCoupon();
        userCoupon.setCouponNo(couponNo);
        userCoupon.setTemplateId(template.getId());
        userCoupon.setUserId(userId);
        userCoupon.setStatus(0);
        userCoupon.setReceivedTime(now);
        userCoupon.setExpireTime(template.getValidEnd());
        return userCoupon;
    }

    private String generateCouponNo() {
        return "C" + System.currentTimeMillis()
                + String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
    }
}
