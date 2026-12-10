-- 出站中间件示例：Host 在发出 HTTP / WebSocket 之前调用本脚本。
-- 返回 { action = "continue", headers = {...} } 可以只改请求头；
-- 返回 { action = "reject", status, message } 则直接拦掉，不发出网络请求。
function handle(req)
  if req.phase ~= 'outbound' then
    return { action = 'continue' }
  end
  local url = tostring(req.url or '')
  if url:find('^file:') or url:find('^ftp:') then
    return { action = 'reject', status = 403, message = 'blocked outbound scheme' }
  end
  -- 冒烟用：命中 /blocked 的请求不发出网络请求，直接由中间件拒绝
  if url:find('/blocked', 1, true) then
    return { action = 'reject', status = 403, message = 'blocked by lua outbound middleware' }
  end
  return {
    action = 'continue',
    headers = { ['User-Agent'] = 'keel-lua/1.0' },
  }
end
