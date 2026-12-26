--[[
脚本名称: zset_copy_topN
描述: 将源有序集合的前 N 名复制到目标有序集合，支持可选的 member 最小值过滤
参数:
  KEYS[1]: 源 ZSET key
  KEYS[2]: 目标 ZSET key
  ARGV[1]: topN (必填) 要扫描的个数 > 0
  ARGV[2]: clearDest (可选，默认 1) 是否在复制前清空目标 1/0
  ARGV[3]: expireSeconds (可选，默认 0) >0 则对目标 key 设置过期时间(秒)
  ARGV[4]: minMemberValue (可选) 如果存在，只有 tonumber(member) >= 此值才复制

返回: {copiedCount, totalSourceSize}
]]--

local src   = KEYS[1]
local dest  = KEYS[2]
local topN  = tonumber(ARGV[1])
local clearDest = tonumber(ARGV[2] or "1")
local expireSeconds = tonumber(ARGV[3] or "0")

if src == dest then
  return {err="src and dest must differ"}
end

-- 获取可选的筛选阈值（注意：Lua 5.1 数值基于 IEEE 754 double，仅保证 2^53 内整数精确比较，不适用于 18~19 位雪花 ID）
local minMemberVal = nil
if ARGV[4] ~= nil and ARGV[4] ~= "" then
    minMemberVal = tonumber(ARGV[4])
    if minMemberVal == nil or minMemberVal ~= minMemberVal or minMemberVal == math.huge or minMemberVal == -math.huge then
        return {err="minMemberValue must be a finite number"}
    end
end

if topN == nil or topN ~= topN or topN == math.huge or topN == -math.huge or topN <= 0 then
  return {err="topN must be a finite number > 0"}
end

-- 1. 清空目标
if clearDest == 1 then
  redis.call('DEL', dest)
end

local size = redis.call('ZCARD', src)
if size == 0 then
  if expireSeconds and expireSeconds > 0 then
    redis.call('EXPIRE', dest, expireSeconds)
  end
  return {0, 0}
end

local n = topN
if n > size then
  n = size
end

-- 2. 取前 n 名并分批 ZADD（每批最多 500 条 = 1000 参数），避免 topN >= 4000 触及 Lua 5.1 unpack 栈上限
local entries = redis.call('ZREVRANGE', src, 0, n - 1, 'WITHSCORES')

local copiedCount = 0
if #entries > 0 then
  local BATCH_ARGS_LIMIT = 1000
  local batchArgs = {}

  for i = 1, #entries, 2 do
    local memberStr = entries[i]
    local score  = entries[i+1]
    local shouldCopy = true

    -- 3. 如果设置了阈值，进行过滤检查
    if minMemberVal then
        local memberNum = tonumber(memberStr)
        -- 如果 member 转不成数字，或者小于阈值，则不复制
        if not memberNum or memberNum < minMemberVal then
            shouldCopy = false
        end
    end

    if shouldCopy then
        table.insert(batchArgs, score)
        table.insert(batchArgs, memberStr)
        copiedCount = copiedCount + 1
        if #batchArgs >= BATCH_ARGS_LIMIT then
            redis.call('ZADD', dest, unpack(batchArgs))
            batchArgs = {}
        end
    end
  end

  if #batchArgs > 0 then
    redis.call('ZADD', dest, unpack(batchArgs))
  end
end

-- 5. 设置过期
if expireSeconds and expireSeconds > 0 then
  redis.call('EXPIRE', dest, expireSeconds)
end

return {copiedCount, size}
