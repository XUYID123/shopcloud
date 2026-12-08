-- 秒杀库存幂等回补脚本：当建单失败、FEFO 分配失败或订单关闭时，安全归还 Redis 活动库存与用户限购计数。
-- KEYS[1]：活动库存 Hash（shop:seckill:v1:stock:{campaignId}）
-- KEYS[2]：用户限购计数 Hash（shop:seckill:v1:users:{campaignId}）
-- KEYS[3]：回补幂等标记（shop:seckill:v1:released:{campaignId}:orderNo）
-- ARGV[1]：skuId
-- ARGV[2]：退回数量（正整数）
-- ARGV[3]：userId
-- ARGV[4]：幂等标记过期秒数
-- 返回值：1=本次执行回补成功，0=该订单已回补过（幂等忽略）或参数非法。
local qty = tonumber(ARGV[2])
local ttl = tonumber(ARGV[4])
if not qty or qty <= 0 or not ttl or ttl <= 0 then
    return 0
end
local acquired = redis.call('SET', KEYS[3], '1', 'NX', 'EX', ttl)
if not acquired then
    return 0
end
if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 1 then
    redis.call('HINCRBY', KEYS[1], ARGV[1], qty)
end
local bought = tonumber(redis.call('HGET', KEYS[2], ARGV[3]) or '0')
if bought > 0 then
    local remaining = bought - qty
    if remaining <= 0 then
        redis.call('HDEL', KEYS[2], ARGV[3])
    else
        redis.call('HSET', KEYS[2], ARGV[3], tostring(remaining))
    end
end
return 1
