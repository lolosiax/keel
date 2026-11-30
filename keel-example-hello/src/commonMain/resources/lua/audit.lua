-- 示例：插件内嵌 Lua。
-- Host 在 onEnable 之前按 plugin.json.scripts.defaults 装载本脚本，并注册成 owner 中间件。
local util = require('lib.util')

-- 中间件入口：返回 { action = "continue" } 或 { action = "respond", status, body }。
function handle(req)
  util.touch(req.path)
  -- preRoute 在路由匹配之后执行；这里拦一个真实存在的 owner 路由
  if req.path == '/api/hello/plain' then
    return { action = 'respond', status = 403, body = 'blocked by lua' }
  end
  return { action = 'continue' }
end

-- 业务调用入口：ctx.plugin.scripts.invoke(handle, "summarize", { text = "..." })
function summarize(args)
  local text = tostring(args and args.text or '')
  return { text = 'lua:' .. text, length = #text }
end
