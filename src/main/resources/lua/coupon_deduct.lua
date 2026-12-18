-- KEYS[1] = coupon:stock:{templateId}
-- KEYS[2] = coupon:claimed:users:{templateId}
-- ARGV[1] = userId
-- ARGV[2] = claimedSetTtlSeconds (<= 0 时不设置过期)
-- 返回值：1 表示预扣成功，0 表示库存不足，-1 表示用户已领取过该模板

local stock = tonumber(redis.call('GET', KEYS[1]) or '0')
if stock <= 0 then
    return 0
end

if redis.call('SADD', KEYS[2], ARGV[1]) == 0 then
    return -1
end

redis.call('DECR', KEYS[1])

local ttl = tonumber(ARGV[2] or '0')
if ttl > 0 and redis.call('TTL', KEYS[2]) < 0 then
    redis.call('EXPIRE', KEYS[2], ttl)
end

return 1
