-- 优化版：具备状态粘性、指数衰减与防震荡机制的风险控制脚本
-- KEYS[1]: 风险画像键 (e.g., "audit:risk:{userId}")
-- ARGV[1]: 当前操作风险分 (incoming_score)
-- ARGV[2]: 当前时间戳 (seconds)
-- ARGV[4]: 观察阈值 (obs_limit, 例如 60)
-- ARGV[5]: 阻断阈值 (block_limit, 例如 80)

local profile_key = KEYS[1]
local incoming_score = tonumber(ARGV[1])
local now = tonumber(ARGV[2])
local obs_limit = tonumber(ARGV[4])
local block_limit = tonumber(ARGV[5])

-- 1. 获取当前状态 (State & Context)
local score = 0
local last_time = now
local prev_state = "NORMAL"

local profile = redis.call('HMGET', profile_key, 'score', 'last_time', 'state')
if profile and profile[1] then
    score = tonumber(profile[1]) or 0
    last_time = tonumber(profile[2]) or now
    prev_state = profile[3] or "NORMAL"
end

-- 2. 指数衰减逻辑：实现“高分难消，低分秒清”
local time_passed = now - last_time
if time_passed > 0 and score > 0 then
    -- 策略：每过 1 分钟，分数保留 92% (相比 0.95 略微加快，但依然具备记忆性)
    local minutes_passed = time_passed / 60.0
    score = score * math.pow(0.92, minutes_passed)
end

-- 抹除浮点数拖尾
if score < 0.5 then score = 0.0 end

-- 3. 累加本次新风险
score = score + incoming_score

-- 4. 核心改进：状态粘性流转逻辑 (Prevent Oscillation)
local final_action = "ALLOW"
local final_state = "NORMAL"
local release_limit = 40.0 -- 🟢 安全水位线：只有降到此分以下才解锁 BLOCKED 状态

if score >= block_limit then
    -- A. 触碰红线：绝对阻断
    final_state = "BLOCKED"
    final_action = "BLOCK"
elseif prev_state == "BLOCKED" and score > release_limit then
    -- B. 状态粘性：即使分数掉下 80，但只要还在 40 以上，维持 BLOCKED
    -- 这样扫描器无法通过短暂停止 1 秒就重新获得访问权
    final_state = "BLOCKED"
    final_action = "BLOCK"
elseif score >= obs_limit then
    -- C. 观察期
    final_state = "OBSERVATION"
    final_action = "WARNING"
else
    -- D. 彻底降至安全线以下：恢复正常
    final_state = "NORMAL"
    final_action = "ALLOW"
end

-- 5. 更新 Redis 记录
redis.call('HMSET', profile_key, 'score', score, 'last_time', now, 'state', final_state)
redis.call('EXPIRE', profile_key, 86400) -- 24 小时物理过期

-- 返回: [状态, 分数, 建议动作]
return {final_state, tostring(score), final_action}