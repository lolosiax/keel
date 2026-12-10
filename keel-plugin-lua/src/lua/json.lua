-- 最小 JSON 编解码器：脚本入参 / 返回值 / msg.post 载荷共用。
-- 只支持 JSON 的子集：对象、数组、字符串、数字、布尔、null。
local json = {}

local escapes = {
  ['"'] = '\\"',
  ['\\'] = '\\\\',
  ['\b'] = '\\b',
  ['\f'] = '\\f',
  ['\n'] = '\\n',
  ['\r'] = '\\r',
  ['\t'] = '\\t',
}

local function quote(s)
  return '"' .. s:gsub('[%z\1-\31\\"]', function(c)
    local e = escapes[c]
    if e then return e end
    return string.format('\\u%04x', c:byte())
  end) .. '"'
end

local function is_array(t)
  local n = #t
  for k in pairs(t) do
    if type(k) ~= 'number' or k < 1 or k > n or k % 1 ~= 0 then return false end
  end
  return true
end

local encode_value

local function encode_table(v, out)
  if is_array(v) then
    out[#out + 1] = '['
    for i = 1, #v do
      if i > 1 then out[#out + 1] = ',' end
      encode_value(v[i], out)
    end
    out[#out + 1] = ']'
  else
    out[#out + 1] = '{'
    local first = true
    for k, val in pairs(v) do
      if not first then out[#out + 1] = ',' end
      first = false
      out[#out + 1] = quote(tostring(k))
      out[#out + 1] = ':'
      encode_value(val, out)
    end
    out[#out + 1] = '}'
  end
end

encode_value = function(v, out)
  local t = type(v)
  if v == nil then
    out[#out + 1] = 'null'
  elseif t == 'boolean' then
    out[#out + 1] = v and 'true' or 'false'
  elseif t == 'number' then
    if v ~= v or v == math.huge or v == -math.huge then
      out[#out + 1] = 'null'
    elseif v == math.floor(v) and math.abs(v) < 1e15 then
      out[#out + 1] = string.format('%d', v)
    else
      out[#out + 1] = string.format('%.14g', v)
    end
  elseif t == 'string' then
    out[#out + 1] = quote(v)
  elseif t == 'table' then
    encode_table(v, out)
  else
    out[#out + 1] = quote(tostring(v))
  end
end

function json.encode(v)
  local out = {}
  encode_value(v, out)
  return table.concat(out)
end

local pos, text

local function skip()
  while pos <= #text do
    local c = text:sub(pos, pos)
    if c == ' ' or c == '\t' or c == '\n' or c == '\r' then
      pos = pos + 1
    else
      break
    end
  end
end

local decode_value

local function decode_string()
  pos = pos + 1
  local buf = {}
  while pos <= #text do
    local c = text:sub(pos, pos)
    if c == '"' then
      pos = pos + 1
      return table.concat(buf)
    end
    if c == '\\' then
      local n = text:sub(pos + 1, pos + 1)
      pos = pos + 2
      if n == '"' or n == '\\' or n == '/' then
        buf[#buf + 1] = n
      elseif n == 'b' then
        buf[#buf + 1] = '\b'
      elseif n == 'f' then
        buf[#buf + 1] = '\f'
      elseif n == 'n' then
        buf[#buf + 1] = '\n'
      elseif n == 'r' then
        buf[#buf + 1] = '\r'
      elseif n == 't' then
        buf[#buf + 1] = '\t'
      elseif n == 'u' then
        local code = tonumber(text:sub(pos, pos + 3), 16) or 63
        pos = pos + 4
        if code < 0x80 then
          buf[#buf + 1] = string.char(code)
        elseif code < 0x800 then
          buf[#buf + 1] = string.char(0xC0 + math.floor(code / 0x40), 0x80 + code % 0x40)
        else
          buf[#buf + 1] = string.char(
            0xE0 + math.floor(code / 0x1000),
            0x80 + math.floor(code / 0x40) % 0x40,
            0x80 + code % 0x40
          )
        end
      else
        error('invalid escape: \\' .. n)
      end
    else
      buf[#buf + 1] = c
      pos = pos + 1
    end
  end
  error('unterminated string')
end

local function decode_number()
  local start = pos
  if text:sub(pos, pos) == '-' then pos = pos + 1 end
  while pos <= #text and text:sub(pos, pos):match('[%d%.eE%+%-]') do
    pos = pos + 1
  end
  local num = tonumber(text:sub(start, pos - 1))
  if num == nil then error('invalid number') end
  return num
end

decode_value = function()
  skip()
  local c = text:sub(pos, pos)
  if c == '"' then
    return decode_string()
  end
  if c == '{' then
    pos = pos + 1
    local obj = {}
    skip()
    if text:sub(pos, pos) == '}' then
      pos = pos + 1
      return obj
    end
    while true do
      skip()
      local key = decode_string()
      skip()
      if text:sub(pos, pos) ~= ':' then error('expected :') end
      pos = pos + 1
      obj[key] = decode_value()
      skip()
      local sep = text:sub(pos, pos)
      pos = pos + 1
      if sep == '}' then return obj end
      if sep ~= ',' then error('expected , or }') end
    end
  end
  if c == '[' then
    pos = pos + 1
    local arr = {}
    skip()
    if text:sub(pos, pos) == ']' then
      pos = pos + 1
      return arr
    end
    while true do
      arr[#arr + 1] = decode_value()
      skip()
      local sep = text:sub(pos, pos)
      pos = pos + 1
      if sep == ']' then return arr end
      if sep ~= ',' then error('expected , or ]') end
    end
  end
  if c == 't' and text:sub(pos, pos + 3) == 'true' then
    pos = pos + 4
    return true
  end
  if c == 'f' and text:sub(pos, pos + 4) == 'false' then
    pos = pos + 5
    return false
  end
  if c == 'n' and text:sub(pos, pos + 3) == 'null' then
    pos = pos + 4
    return nil
  end
  return decode_number()
end

function json.decode(s)
  if s == nil or s == '' then return nil end
  text = s
  pos = 1
  local value = decode_value()
  skip()
  return value
end

return json
