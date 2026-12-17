package com.campus.coupon.coupon.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.coupon.coupon.constant.CouponRedisKeys;
import com.campus.coupon.template.entity.CouponTemplate;
import com.campus.coupon.template.mapper.CouponTemplateMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
public class CouponReconcileTask {
    @Resource
    private CouponTemplateMapper couponTemplateMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Scheduled(fixedDelay = 5 * 60 * 1000)
    public void reconcile() {
        long lastId = 0L;
        while (true) {
            List<CouponTemplate> templates = couponTemplateMapper.selectList(
                    new LambdaQueryWrapper<CouponTemplate>()
                            .eq(CouponTemplate::getStatus, 1)
                            .gt(CouponTemplate::getId, lastId)
                            .orderByAsc(CouponTemplate::getId)
                            .last("LIMIT 100")
            );
            if (templates.isEmpty()) {
                break;
            }

            for (CouponTemplate t : templates) {
                lastId = t.getId();
                reconcileSingleTemplate(t);
            }
        }
    }

    private void reconcileSingleTemplate(CouponTemplate t) {
        String key = CouponRedisKeys.stockKey(t.getId());
        int dbRemaining = Math.max(0, t.getTotalQuantity() - t.getIssuedQuantity());

        String redisStock = stringRedisTemplate.opsForValue().get(key);
        if (redisStock == null) {
            Boolean inserted = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, String.valueOf(dbRemaining));
            if (Boolean.TRUE.equals(inserted)) {
                log.warn("模板[{}] Redis库存缺失，已安全补录(setIfAbsent)为 {}",
                        t.getTemplateNo(), dbRemaining);
            } else {
                log.info("模板[{}] Redis库存已被并发初始化，跳过对账补录", t.getTemplateNo());
            }
            return;
        }

        long parsedRedisStock;
        try {
            parsedRedisStock = Long.parseLong(redisStock);
        } catch (NumberFormatException e) {
            log.error("模板[{}] Redis库存数据格式异常，跳过本条核对：raw={}",
                    t.getTemplateNo(), redisStock, e);
            return;
        }

        long diff = parsedRedisStock - dbRemaining;
        if (diff != 0) {
            log.warn("模板[{}] Redis库存与DB差异：redis={}, dbRemaining={}, diff={}",
                    t.getTemplateNo(), parsedRedisStock, dbRemaining, diff);
        }
    }
}
