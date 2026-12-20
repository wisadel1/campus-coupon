package com.campus.coupon.coupon.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.campus.coupon.agent.client.InvariantOpsAlertClient;
import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.common.TraceIdFilter;
import com.campus.coupon.coupon.config.CouponRabbitConfig;
import com.campus.coupon.coupon.constant.ClaimStatus;
import com.campus.coupon.coupon.entity.UserCoupon;
import com.campus.coupon.coupon.mapper.UserCouponMapper;
import com.campus.coupon.coupon.service.impl.CouponClaimStateHelper;
import com.campus.coupon.template.entity.CouponTemplate;
import com.campus.coupon.template.mapper.CouponTemplateMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 异步领券消息消费者与死信补偿消费者。
 */
@Slf4j
@Component
public class CouponClaimConsumer {
    @Resource
    private UserCouponMapper userCouponMapper;

    @Resource
    private CouponTemplateMapper couponTemplateMapper;

    @Resource
    private TransactionTemplate transactionTemplate;

    @Resource
    private CouponClaimStateHelper claimStateHelper;

    @Autowired(required = false)
    private InvariantOpsAlertClient alertClient;

    @RabbitListener(queues = CouponRabbitConfig.CLAIM_QUEUE)
    public void consumeClaim(CouponClaimMessage message) {
        if (message == null || message.getCouponNo() == null
                || message.getTemplateId() == null || message.getUserId() == null) {
            throw new AmqpRejectAndDontRequeueException("领券消息缺少必填字段，直接拒绝入死信");
        }

        String prevTrace = bindTraceId(message.getTraceId());
        try {
            UserCoupon userCoupon = buildUserCoupon(message);
            transactionTemplate.executeWithoutResult(status -> {
                userCouponMapper.insert(userCoupon);
                int updated = couponTemplateMapper.update(null, new LambdaUpdateWrapper<CouponTemplate>()
                        .eq(CouponTemplate::getId, message.getTemplateId())
                        .apply("issued_quantity < total_quantity")
                        .setIncrBy(CouponTemplate::getIssuedQuantity, 1));
                if (updated != 1) {
                    throw new BusinessException(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT);
                }
            });
            claimStateHelper.markClaimStatus(message.getCouponNo(), ClaimStatus.SUCCESS);
        } catch (DuplicateKeyException e) {
            handleDuplicateKey(message, e);
        } catch (BusinessException e) {
            // 数据库实际库存已耗尽，事务已回滚；只清理防重标记，不回增 Redis 库存以免触发超卖循环
            log.error("异步领券因数据库库存不足失败：couponNo={}, templateId={}, userId={}, code={}",
                    message.getCouponNo(), message.getTemplateId(), message.getUserId(), e.getCode());
            claimStateHelper.removeClaimedUserOnly(
                    message.getTemplateId(),
                    message.getUserId(),
                    "数据库真实库存不足"
            );
            claimStateHelper.markClaimStatus(message.getCouponNo(), ClaimStatus.FAILED);
        } finally {
            restoreTraceId(prevTrace);
        }
    }

    @RabbitListener(queues = CouponRabbitConfig.CLAIM_DLQ)
    public void consumeDeadLetter(CouponClaimMessage message) {
        if (message == null || message.getCouponNo() == null
                || message.getTemplateId() == null || message.getUserId() == null) {
            log.error("死信队列收到非法领券消息：{}", message);
            return;
        }

        String prevTrace = bindTraceId(message.getTraceId());
        try {
            UserCoupon landed = userCouponMapper.selectOne(new LambdaQueryWrapper<UserCoupon>()
                    .eq(UserCoupon::getCouponNo, message.getCouponNo()));
            if (landed != null) {
                log.info("死信检查发现券已成功落库，修补状态为SUCCESS并跳过回滚：couponNo={}",
                        message.getCouponNo());
                claimStateHelper.markClaimStatus(message.getCouponNo(), ClaimStatus.SUCCESS);
                return;
            }

            log.error("领券消息重试耗尽进入死信队列，执行Redis补偿回滚：couponNo={}, templateId={}, userId={}",
                    message.getCouponNo(), message.getTemplateId(), message.getUserId());
            claimStateHelper.rollbackRedisClaim(
                    message.getTemplateId(),
                    message.getUserId(),
                    "死信队列补偿回滚"
            );
            claimStateHelper.markClaimStatus(message.getCouponNo(), ClaimStatus.FAILED);
            if (alertClient != null && message.getTemplateNo() != null) {
                alertClient.reportAnomalyAsync(
                        "CLAIM_DLQ",
                        "CLAIM_DLQ",
                        message.getTemplateNo(),
                        "HIGH",
                        "领券消息重试耗尽进入死信队列并已补偿回滚: couponNo=" + message.getCouponNo(),
                        Map.of(
                                "couponNo", message.getCouponNo(),
                                "templateId", message.getTemplateId(),
                                "userId", message.getUserId()
                        )
                );
            }
        } finally {
            restoreTraceId(prevTrace);
        }
    }

    private String bindTraceId(String traceId) {
        String prev = MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY);
        if (traceId != null && !traceId.isBlank()) {
            MDC.put(TraceIdFilter.MDC_TRACE_ID_KEY, traceId);
        }
        return prev;
    }

    private void restoreTraceId(String prev) {
        if (prev != null) {
            MDC.put(TraceIdFilter.MDC_TRACE_ID_KEY, prev);
        } else {
            MDC.remove(TraceIdFilter.MDC_TRACE_ID_KEY);
        }
    }

    private void handleDuplicateKey(CouponClaimMessage message, DuplicateKeyException e) {
        UserCoupon existing = userCouponMapper.selectOne(new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getUserId, message.getUserId())
                .eq(UserCoupon::getTemplateId, message.getTemplateId()));

        if (existing != null && message.getCouponNo().equals(existing.getCouponNo())) {
            // 同一条消息在落库成功后发生 Broker 重投，幂等确认并跳过库存回滚
            log.info("领券消息幂等重投确认，直接ACK：couponNo={}, templateId={}, userId={}",
                    message.getCouponNo(), message.getTemplateId(), message.getUserId());
            claimStateHelper.markClaimStatus(message.getCouponNo(), ClaimStatus.SUCCESS);
            return;
        }

        if (existing != null) {
            // 同一用户并发穿透 Redis 产生第二张券号，仅回滚多扣的库存，保留防重标记
            log.warn("并发重复领券被唯一索引拦截，回滚多扣Redis库存：msgCouponNo={}, existingCouponNo={}, templateId={}, userId={}",
                    message.getCouponNo(), existing.getCouponNo(), message.getTemplateId(), message.getUserId());
            claimStateHelper.rollbackRedisStockOnly(
                    message.getTemplateId(),
                    message.getUserId(),
                    "并发重复领券冲突"
            );
            claimStateHelper.markClaimStatus(message.getCouponNo(), ClaimStatus.FAILED);
            return;
        }

        throw new AmqpRejectAndDontRequeueException(
                "触发唯一索引冲突但未查询到同用户模板记录，转入死信排查: " + message.getCouponNo(),
                e
        );
    }

    private UserCoupon buildUserCoupon(CouponClaimMessage message) {
        UserCoupon userCoupon = new UserCoupon();
        userCoupon.setCouponNo(message.getCouponNo());
        userCoupon.setTemplateId(message.getTemplateId());
        userCoupon.setUserId(message.getUserId());
        userCoupon.setStatus(0);
        userCoupon.setReceivedTime(message.getCreatedAt() != null ? message.getCreatedAt() : LocalDateTime.now());
        userCoupon.setExpireTime(message.getExpireTime());
        return userCoupon;
    }
}
