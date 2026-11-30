-- 每个脚本 state 的预置环境：自定义 require 与 print。
-- log / metrics / msg / shared 由 C 侧注入。
local loaded = {}

function require(name)
  local key = tostring(name)
  if loaded[key] ~= nil then return loaded[key] end
  local src = __keel_module(key)
  if not src then error('module not found: ' .. key, 2) end
  local chunk, err = load(src, '@' .. key)
  if not chunk then error(err, 2) end
  local result = chunk()
  if result == nil then result = true end
  loaded[key] = result
  return result
end

-- 脚本没有真实 stdout：print 走日志缓冲，由 Host drain 后写入 Host 日志。
function print(...)
  local parts = {}
  for i = 1, select('#', ...) do
    parts[#parts + 1] = tostring(select(i, ...))
  end
  log.info(table.concat(parts, '\t'))
end
