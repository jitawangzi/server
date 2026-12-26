--[[
脚本名称: zset_adjust_score
描述: 原子增减 ZSET 成员整数分数，支持不存在时按默认底分初始化、下限钳位，并写入时间小数位权重
参数:
  KEYS[1]: 目标 ZSET key
  ARGV[1]: member (成员 ID 字符串)
  ARGV[2]: delta (整数增量，可为负)
  ARGV[3]: defaultInitScore (成员不存在时的初始整数底分，如 1000 或 0)
  ARGV[4]: minScore (最低整数分数下限，如 0)
  ARGV[5]: timeFraction (时间小数位权重，范围 [0, 1)，默认 0)

返回: 更新后的整数分数 (integer)
]]--

local key = KEYS[1]
local member = ARGV[1]
local delta = tonumber(ARGV[2])
local defaultInit = tonumber(ARGV[3] or "0")
local minScore = tonumber(ARGV[4] or "0")
local timeFraction = tonumber(ARGV[5] or "0")

if member == nil or member == "" then
    return {err="zset_adjust_score member must not be empty"}
end
if delta == nil or delta ~= delta or delta == math.huge or delta == -math.huge
    or defaultInit == nil or defaultInit ~= defaultInit or defaultInit == math.huge or defaultInit == -math.huge
    or minScore == nil or minScore ~= minScore or minScore == math.huge or minScore == -math.huge
    or timeFraction == nil or timeFraction ~= timeFraction or timeFraction < 0 or timeFraction >= 1 then
    return {err="zset_adjust_score invalid numeric arguments"}
end

local cur = redis.call('ZSCORE', key, member)
local base
if cur then
    base = math.floor(tonumber(cur))
else
    base = defaultInit
end

local nextInt = base + delta
if nextInt < minScore then
    nextInt = minScore
end

local combined = nextInt + timeFraction
redis.call('ZADD', key, combined, member)
return nextInt
