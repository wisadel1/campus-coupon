package com.campus.coupon.template.service.impl;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.common.PageResponse;
import com.campus.coupon.coupon.constant.CouponRedisKeys;
import com.campus.coupon.template.constant.TemplateRedisKeys;
import com.campus.coupon.template.dto.StockResponse;
import com.campus.coupon.template.dto.TemplateCreateRequest;
import com.campus.coupon.template.dto.TemplateResponse;
import com.campus.coupon.template.entity.CouponTemplate;
import com.campus.coupon.template.mapper.CouponTemplateMapper;
import com.campus.coupon.template.service.CouponTemplateService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

@Slf4j
@Service
public class CouponTemplateServiceImpl implements CouponTemplateService {
    private static final String NULL_CACHE_VALUE = "__NULL__";
    private static final Duration DETAIL_CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration NULL_CACHE_TTL = Duration.ofMinutes(2);
    private static final long SINGLEFLIGHT_WAIT_SECONDS = 5L;

    @Resource
    private CouponTemplateMapper couponTemplateMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Value("${app.cache.template-detail-enabled:true}")
    private boolean templateDetailCacheEnabled;

    private final ConcurrentHashMap<String, CompletableFuture<TemplateResponse>> inFlightDetailLoads =
            new ConcurrentHashMap<>();

    @Override
    @Transactional(rollbackFor = Exception.class)
    public String createTemplate(TemplateCreateRequest request){
        if(!request.getValidStart().isBefore(request.getValidEnd())){
            throw new BusinessException(ErrorCode.INVALID_PARAMETER);
        }

        CouponTemplate template = new CouponTemplate();
        template.setTemplateNo(generateTemplateNo());
        template.setName(request.getName());
        template.setTotalQuantity(request.getTotalQuantity());
        template.setIssuedQuantity(0);
        template.setValidStart(request.getValidStart());
        template.setValidEnd(request.getValidEnd());
        template.setStatus(1);
        template.setCreatedAt(LocalDateTime.now());

        couponTemplateMapper.insert(template);
        //在数据库操作完成且成功后进行redis插入，避免数据库提交失败回滚而redis提交成功造成的数据差异
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit(){
                        stringRedisTemplate.opsForValue().set(
                                CouponRedisKeys.stockKey(template.getId()),
                                String.valueOf(template.getTotalQuantity())
                        );
                    }
                }
        );
        return template.getTemplateNo();
    }

    @Override
    public TemplateResponse getByTemplateNo(String templateNo) {
        if (!templateDetailCacheEnabled) {
            return toResponse(getTemplateByNo(templateNo));
        }

        String key = TemplateRedisKeys.detailKey(templateNo);

        // 1. 无锁并发读缓存
        TemplateResponse cached = readDetailCacheOrThrow(key);
        if (cached != null) {
            return cached;
        }

        // 2. Singleflight 请求合并：同一 templateNo 只放一个在途请求回源查库
        CompletableFuture<TemplateResponse> newFuture = new CompletableFuture<>();
        CompletableFuture<TemplateResponse> existingFuture =
                inFlightDetailLoads.putIfAbsent(templateNo, newFuture);
        if (existingFuture != null) {
            return awaitInFlight(existingFuture);
        }

        try {
            // Double-Check：防止上一个刚结束的请求已写好缓存
            TemplateResponse doubleChecked = readDetailCacheOrThrow(key);
            if (doubleChecked != null) {
                newFuture.complete(doubleChecked);
                return doubleChecked;
            }

            TemplateResponse response = loadFromDbAndWriteCache(templateNo, key);
            newFuture.complete(response);
            return response;
        } catch (Throwable t) {
            newFuture.completeExceptionally(t);
            throw t;
        } finally {
            inFlightDetailLoads.remove(templateNo, newFuture);
        }
    }

    @Override
    public PageResponse<TemplateResponse> pageList(Long current, Long size){
        Page<CouponTemplate> page = new Page<>(current, size);
        Page<CouponTemplate> result = couponTemplateMapper.selectPage(page, null);

        List<TemplateResponse> records = result.getRecords().stream().map(this::toResponse).collect(Collectors.toList());

        return PageResponse.of(result.getTotal(), result.getCurrent(), result.getSize(), records);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateTemplate(String templateNo, TemplateCreateRequest request){
        if(!request.getValidStart().isBefore(request.getValidEnd())){
            throw new BusinessException(ErrorCode.INVALID_PARAMETER);
        }

        CouponTemplate existing = getTemplateByNo(templateNo);
        if(request.getTotalQuantity() < existing.getIssuedQuantity()){
            throw new BusinessException(ErrorCode.INVALID_PARAMETER);
        }

        int stockDelta = request.getTotalQuantity() - existing.getTotalQuantity();

        existing.setName(request.getName());
        existing.setTotalQuantity(request.getTotalQuantity());
        existing.setValidStart(request.getValidStart());
        existing.setValidEnd(request.getValidEnd());
        couponTemplateMapper.updateById(existing);

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        if (stockDelta != 0) {
                            try {
                                stringRedisTemplate.opsForValue().increment(
                                        CouponRedisKeys.stockKey(existing.getId()),
                                        stockDelta
                                );
                            } catch (DataAccessException e) {
                                log.error("更新模板库存同步Redis失败，需对账核查：templateId={}, delta={}",
                                        existing.getId(), stockDelta, e);
                            }
                        }
                        evictDetailCacheSafely(templateNo);
                    }
                }
        );
    }

    @Override
    public StockResponse getStock(String templateNo){
        CouponTemplate template = getTemplateByNo(templateNo);
        StockResponse response = new StockResponse();
        String redisStock = stringRedisTemplate.opsForValue().get(
                CouponRedisKeys.stockKey(template.getId())
        );
        if(redisStock == null){
            throw new BusinessException(ErrorCode.STOCK_CACHE_MISSING);
        }

        int redisRemaining;
        try{
            redisRemaining = Integer.parseInt(redisStock);
        }catch (NumberFormatException e){
            throw new BusinessException(ErrorCode.STOCK_CACHE_INVALID);
        }
        int dbRemaining = template.getTotalQuantity() - template.getIssuedQuantity();
        response.setTemplateNo(templateNo);
        response.setTotalQuantity(template.getTotalQuantity());
        response.setIssuedQuantity(template.getIssuedQuantity());
        response.setDbRemaining(dbRemaining);
        response.setRedisRemaining(redisRemaining);
        return response;
    }

    private TemplateResponse readDetailCacheOrThrow(String key) {
        String cached;
        try {
            cached = stringRedisTemplate.opsForValue().get(key);
        } catch (DataAccessException e) {
            log.warn("读取模板详情缓存失败，降级直查数据库：key={}", key, e);
            return null;
        }
        if (cached == null) {
            return null;
        }
        if (NULL_CACHE_VALUE.equals(cached)) {
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_FOUND);
        }
        try {
            return JSON.parseObject(cached, TemplateResponse.class);
        } catch (Exception e) {
            log.warn("模板详情缓存反序列化失败，回源重建：key={}", key, e);
            return null;
        }
    }

    private TemplateResponse loadFromDbAndWriteCache(String templateNo, String key) {
        CouponTemplate template = couponTemplateMapper.selectOne(
                new LambdaQueryWrapper<CouponTemplate>()
                        .eq(CouponTemplate::getTemplateNo, templateNo)
        );
        if (template == null) {
            writeCacheSafely(key, NULL_CACHE_VALUE, NULL_CACHE_TTL);
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_FOUND);
        }

        TemplateResponse response = toResponse(template);
        Duration jitterTtl = DETAIL_CACHE_TTL.plusSeconds(
                ThreadLocalRandom.current().nextInt(120)
        );
        writeCacheSafely(key, JSON.toJSONString(response), jitterTtl);
        return response;
    }

    private void writeCacheSafely(String key, String value, Duration ttl) {
        try {
            stringRedisTemplate.opsForValue().set(key, value, ttl);
        } catch (DataAccessException e) {
            log.warn("写入模板详情缓存失败（不影响本次返回）：key={}", key, e);
        }
    }

    private void evictDetailCacheSafely(String templateNo) {
        String key = TemplateRedisKeys.detailKey(templateNo);
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                stringRedisTemplate.delete(key);
                return;
            } catch (DataAccessException e) {
                log.warn("删除模板详情缓存失败（第{}次尝试）：templateNo={}", attempt, templateNo, e);
            }
        }
        log.error("删除模板详情缓存最终失败，等待TTL过期或人工清理：templateNo={}", templateNo);
    }

    private TemplateResponse awaitInFlight(CompletableFuture<TemplateResponse> future) {
        try {
            return future.get(SINGLEFLIGHT_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待模板详情查询结果时被中断", e);
        } catch (TimeoutException e) {
            throw new IllegalStateException("等待模板详情查询结果超时", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("模板详情查询失败", cause);
        }
    }

    private TemplateResponse toResponse(CouponTemplate template){
        TemplateResponse resp = new TemplateResponse();
        resp.setTemplateNo(template.getTemplateNo());
        resp.setName(template.getName());
        resp.setTotalQuantity(template.getTotalQuantity());
        resp.setIssuedQuantity(template.getIssuedQuantity());
        resp.setValidStart(template.getValidStart());
        resp.setValidEnd(template.getValidEnd());
        resp.setStatus(template.getStatus());
        return resp;
    }

    private String generateTemplateNo(){
        return "T" + System.currentTimeMillis()
                + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
    }

    private CouponTemplate getTemplateByNo(String templateNo){
        CouponTemplate template = couponTemplateMapper.selectOne(
                new LambdaQueryWrapper<CouponTemplate>()
                        .eq(CouponTemplate::getTemplateNo, templateNo)
        );
        if(template == null){
            throw new BusinessException(ErrorCode.TEMPLATE_NOT_FOUND);
        }
        return template;
    }
}
