package com.campus.coupon.coupon.service.impl;

import com.campus.coupon.coupon.constant.ClaimStatus;
import com.campus.coupon.coupon.constant.CouponRedisKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CouponClaimStateHelperTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private SetOperations<String, String> setOperations;

    @InjectMocks
    private CouponClaimStateHelper claimStateHelper;

    @BeforeEach
    void setUp() {
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(stringRedisTemplate.opsForSet()).thenReturn(setOperations);
    }

    @Test
    void rollbackRedisStockOnly_incrementsStockWithoutRemovingUser() {
        claimStateHelper.rollbackRedisStockOnly(10L, 1001L, "dup");

        verify(valueOperations).increment(CouponRedisKeys.stockKey(10L));
        verify(setOperations, never()).remove(any(), any());
    }

    @Test
    void rollbackRedisClaim_incrementsStockAndRemovesClaimedUser() {
        claimStateHelper.rollbackRedisClaim(10L, 1001L, "mq fail");

        verify(valueOperations).increment(CouponRedisKeys.stockKey(10L));
        verify(setOperations).remove(CouponRedisKeys.claimedUsersKey(10L), "1001");
    }

    @Test
    void rollbackRedisClaim_stockIncrementFailureStillAttemptsSetRemoval() {
        when(valueOperations.increment(CouponRedisKeys.stockKey(10L)))
                .thenThrow(new RedisConnectionFailureException("redis blip"));

        claimStateHelper.rollbackRedisClaim(10L, 1001L, "mq fail");

        verify(setOperations).remove(CouponRedisKeys.claimedUsersKey(10L), "1001");
    }

    @Test
    void markClaimStatus_writesKeyWithTtl() {
        claimStateHelper.markClaimStatus("C100", ClaimStatus.PROCESSING);

        verify(valueOperations).set(
                any(),
                org.mockito.ArgumentMatchers.eq(ClaimStatus.PROCESSING),
                any()
        );
    }
}
