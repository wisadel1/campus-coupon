package com.campus.coupon.coupon.constant;

public class CouponRedisKeys {
    private CouponRedisKeys(){}

    public static String stockKey(Long templateId){
        return "coupon:stock:" + templateId;
    }

    public static String claimedUsersKey(Long templateId){
        return "coupon:claimed:users:" + templateId;
    }

    public static String claimStatusKey(String couponNo){
        return "coupon:claim:status:" + couponNo;
    }
}
