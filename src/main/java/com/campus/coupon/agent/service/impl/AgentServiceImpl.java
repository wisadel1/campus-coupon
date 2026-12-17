package com.campus.coupon.agent.service.impl;

import com.campus.coupon.agent.dto.request.AgentStockRequest;
import com.campus.coupon.agent.service.AgentService;
import com.campus.coupon.template.dto.StockResponse;
import com.campus.coupon.template.service.impl.CouponTemplateServiceImpl;
import jakarta.annotation.Resource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class AgentServiceImpl implements AgentService {

    @Resource
    private CouponTemplateServiceImpl couponTemplateService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public StockResponse getStock(String templateNo){
        return couponTemplateService.getStock(templateNo);
    }
}
