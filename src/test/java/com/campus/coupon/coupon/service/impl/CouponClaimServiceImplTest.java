package com.campus.coupon.coupon.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.campus.coupon.common.BusinessException;
import com.campus.coupon.common.ErrorCode;
import com.campus.coupon.coupon.constant.CouponRedisKeys;
import com.campus.coupon.coupon.dto.ClaimRequest;
import com.campus.coupon.coupon.entity.UserCoupon;
import com.campus.coupon.coupon.mapper.UserCouponMapper;
import com.campus.coupon.template.entity.CouponTemplate;
import com.campus.coupon.template.mapper.CouponTemplateMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponClaimServiceImplTest {

    @Mock
    private CouponTemplateMapper couponTemplateMapper;

    @Mock
    private UserCouponMapper userCouponMapper;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private RedisScript<Long> couponDeductScript;

    @Mock
    private TransactionTemplate transactionTemplate;

    @InjectMocks
    private CouponClaimServiceImpl couponClaimService;

    private ClaimRequest request;
    private CouponTemplate activeTemplate;

    @BeforeAll
    static void initMybatisPlusTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, CouponTemplate.class);
        TableInfoHelper.initTableInfo(assistant, UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        request = new ClaimRequest();
        request.setTemplateNo("T202601");
        request.setUserId(1001L);

        activeTemplate = new CouponTemplate();
        activeTemplate.setId(10L);
        activeTemplate.setTemplateNo("T202601");
        activeTemplate.setTotalQuantity(100);
        activeTemplate.setIssuedQuantity(10);
        activeTemplate.setStatus(1);
        activeTemplate.setValidStart(LocalDateTime.now().minusDays(1));
        activeTemplate.setValidEnd(LocalDateTime.now().plusDays(1));

        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
    }

    @Test
    void claim_success_insertsCouponAndIncrementsIssuedQuantity() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(
                eq(couponDeductScript),
                eq(Collections.singletonList(CouponRedisKeys.stockKey(10L)))
        )).thenReturn(1L);
        when(couponTemplateMapper.update(eq(null), any())).thenReturn(1);

        String couponNo = couponClaimService.claim(request);

        assertNotNull(couponNo);
        assertTrue(couponNo.startsWith("C"));
        verify(userCouponMapper).insert(any(UserCoupon.class));
        verify(couponTemplateMapper).update(eq(null), any());
        verify(valueOperations, never()).increment(any());
    }

    @Test
    void claim_templateNotFound_throwsTemplateNotFound() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(null);

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.TEMPLATE_NOT_FOUND.getCode(), ex.getCode());
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), any());
    }

    @Test
    void claim_templateDisabled_throwsWithoutTouchingRedis() {
        activeTemplate.setStatus(0);
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.TEMPLATE_DISABLED.getCode(), ex.getCode());
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), any());
    }

    @Test
    void claim_templateExpired_throwsWithoutTouchingRedis() {
        activeTemplate.setValidEnd(LocalDateTime.now().minusMinutes(1));
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.TEMPLATE_NOT_ACTIVE.getCode(), ex.getCode());
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), any());
    }

    @Test
    void claim_redisUnavailable_throwsRedisUnavailable() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(eq(couponDeductScript), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.REDIS_UNAVAILABLE.getCode(), ex.getCode());
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    void claim_redisInsufficient_throwsWithoutTouchingDb() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(eq(couponDeductScript), any())).thenReturn(0L);

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT.getCode(), ex.getCode());
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    void claim_duplicateKey_rollsBackRedisAndThrowsRepeatedClaim() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(eq(couponDeductScript), any())).thenReturn(1L);
        when(userCouponMapper.insert(any(UserCoupon.class)))
                .thenThrow(new DuplicateKeyException("uk_user_template"));

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.TEMPLATE_REPEATED_CLAIM.getCode(), ex.getCode());
        verify(valueOperations).increment(CouponRedisKeys.stockKey(10L));
    }

    @Test
    void claim_templateUpdateZeroRows_rollsBackRedisAndThrowsInsufficient() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(eq(couponDeductScript), any())).thenReturn(1L);
        when(couponTemplateMapper.update(eq(null), any())).thenReturn(0);

        BusinessException ex = assertThrows(
                BusinessException.class,
                () -> couponClaimService.claim(request)
        );

        assertEquals(ErrorCode.TEMPLATE_STOCK_INSUFFICIENT.getCode(), ex.getCode());
        verify(valueOperations).increment(CouponRedisKeys.stockKey(10L));
    }

    @Test
    void claim_unexpectedDbError_rollsBackRedisAndRethrows() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(eq(couponDeductScript), any())).thenReturn(1L);
        when(userCouponMapper.insert(any(UserCoupon.class)))
                .thenThrow(new DataAccessResourceFailureException("mysql timeout"));

        assertThrows(
                DataAccessResourceFailureException.class,
                () -> couponClaimService.claim(request)
        );

        verify(valueOperations).increment(CouponRedisKeys.stockKey(10L));
    }

    @Test
    void claim_redisRollbackFails_doesNotMaskPrimaryException() {
        when(couponTemplateMapper.selectOne(any())).thenReturn(activeTemplate);
        when(stringRedisTemplate.execute(eq(couponDeductScript), any())).thenReturn(1L);
        when(userCouponMapper.insert(any(UserCoupon.class)))
                .thenThrow(new DataAccessResourceFailureException("mysql down"));
        when(valueOperations.increment(CouponRedisKeys.stockKey(10L)))
                .thenThrow(new RedisConnectionFailureException("redis also down"));

        assertThrows(
                DataAccessResourceFailureException.class,
                () -> couponClaimService.claim(request)
        );
    }
}
