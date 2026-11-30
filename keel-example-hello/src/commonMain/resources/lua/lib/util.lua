-- 示例模块：lua/lib/util.lua 以 require('lib.util') 加载。
-- 脚本没有真实文件系统 / 标准输出；log 与 metrics 由 C 侧收口，Host 定时 drain。
local M = {}

local hits = 0

function M.touch(path)
  hits = hits + 1
  log.info('audit ' .. hits .. ' ' .. tostring(path))
  metrics.inc('audit.hits', 1)
end

function M.hits()
  return hits
end

return M
