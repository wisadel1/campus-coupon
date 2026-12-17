package com.campus.coupon.coupon.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.coupon.constant.CouponRedisKeys;
import com.campus.coupon.coupon.dto.ClaimRequest;
import com.campus.coupon.coupon.entity.UserCoupon;
import com.campus.coupon.coupon.mapper.UserCouponMapper;
import com.campus.coupon.coupon.service.CouponClaimService;
import com.campus.coupon.template.entity.CouponTemplate;
import com.campus.coupon.template.mapper.CouponTemplateMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.ThreadLocalRandom;

@Slf4j
@Service
public class CouponClaimServiceImpl implements CouponClaimService {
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



    @Override
    public String claim(ClaimRequest request){
        CouponTemplate template = couponTemplateMapper.selectOne(new LambdaQueryWrapper<CouponTemplate>()
                .eq(CouponTemplate::getTemplateNo, request.getTemplateNo()));
        if(template == null){
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_FOUND);
        }
        validateTemplateClaimable(template);

        Long result;
        try{
            result = stringRedisTemplate.execute(couponDeductScript,
                    Collections.singletonList(CouponRedisKeys.stockKey(template.getId())));
        }catch (DataAccessException e){
            log.error("Redis预扣库存失败：templateId={}, userId={}", template.getId(), request.getUserId(), e);
            throw new BusinessException(ErrorCode.REDIS_UNAVAILABLE);
        }

        if(result == null || result == 0L){
            throw new BusinessException(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT);
        }

        try{
            UserCoupon userCoupon = buildUserCoupon(template, request.getUserId());
            transactionTemplate.executeWithoutResult(status -> {
                userCouponMapper.insert(userCoupon);
                int updated = couponTemplateMapper.update(null, new LambdaUpdateWrapper<CouponTemplate>()
                        .eq(CouponTemplate::getTemplateNo, request.getTemplateNo())
                        .apply("issued_quantity < total_quantity")
                        .setIncrBy(CouponTemplate::getIssuedQuantity, 1));
                if(updated != 1){
                    throw new BusinessException(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT);
                }
            });

            return userCoupon.getCouponNo();
        }catch (DuplicateKeyException e){
            rollbackRedisStock(template.getId(), request.getUserId(), "用户重复领取");
            throw new BusinessException(ErrorCode.TEMPLATE_REPEATED_CLAIM);
        }catch (BusinessException e){
            rollbackRedisStock(template.getId(), request.getUserId(), "数据库库存校验未通过");
            throw e;
        }catch (Exception e){
            rollbackRedisStock(template.getId(), request.getUserId(), "领券落库异常");
            throw e;
        }
    }

    private void validateTemplateClaimable(CouponTemplate template){
        if(!Integer.valueOf(1).equals(template.getStatus())){
            throw new BusinessException(ErrorCode.TEMPLATE_DISABLED);
        }
        LocalDateTime now = LocalDateTime.now();
        if((template.getValidStart() != null && now.isBefore(template.getValidStart()))
                || (template.getValidEnd() != null && now.isAfter(template.getValidEnd()))){
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_ACTIVE);
        }
    }

    private void rollbackRedisStock(Long templateId, Long userId, String reason){
        try{
            stringRedisTemplate.opsForValue().increment(CouponRedisKeys.stockKey(templateId));
            log.warn("{}，已回滚Redis库存：userId={}, templateId={}", reason, userId, templateId);
        }catch (Exception rollbackEx){
            log.error("{}且Redis库存回滚失败，需人工核对：userId={}, templateId={}",
                    reason, userId, templateId, rollbackEx);
        }
    }

    private UserCoupon buildUserCoupon(CouponTemplate template, Long userId){
        UserCoupon userCoupon = new UserCoupon();
        userCoupon.setCouponNo(generateCouponNo());
        userCoupon.setTemplateId(template.getId());
        userCoupon.setUserId(userId);
        userCoupon.setStatus(0);
        userCoupon.setReceivedTime(LocalDateTime.now());
        userCoupon.setExpireTime(template.getValidEnd());
        return userCoupon;
    }

    private String generateCouponNo(){
        return "C" + System.currentTimeMillis()
                + String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
    }
}
