-- 秒杀前置原子预扣脚本：在单线程 Redis 内完成活动存在性检查、用户限购判断与库存扣减。
-- KEYS[1]：活动库存 Hash（shop:seckill:v1:stock:{campaignId}），field 为 skuId
-- KEYS[2]：用户限购计数 Hash（shop:seckill:v1:users:{campaignId}），field 为 userId
-- ARGV[1]：skuId
-- ARGV[2]：本次购买数量（正整数）
-- ARGV[3]：userId
-- ARGV[4]：每用户限购上限（正整数）
-- 返回值：1=扣减成功，0=库存不足，-1=活动未预热或商品不存在，-2=超出每用户限购。
local rawStock = redis.call('HGET', KEYS[1], ARGV[1])
if not rawStock then
    return -1
end
local stock = tonumber(rawStock)
local qty = tonumber(ARGV[2])
local maxPerUser = tonumber(ARGV[4])
if not stock or not qty or qty <= 0 or not maxPerUser or maxPerUser <= 0 then
    return -1
end
local bought = tonumber(redis.call('HGET', KEYS[2], ARGV[3]) or '0')
if bought + qty > maxPerUser then
    return -2
end
if stock < qty then
    return 0
end
redis.call('HINCRBY', KEYS[1], ARGV[1], -qty)
redis.call('HINCRBY', KEYS[2], ARGV[3], qty)
return 1
