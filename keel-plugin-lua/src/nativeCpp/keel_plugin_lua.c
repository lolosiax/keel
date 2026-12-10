/*
 * Lua 5.4 脚本能力包（`kind: capability`，`provides: ["lua"]`）。
 *
 * Host 与原生插件共用同一份 KeelScriptApi：Host 用它执行脚本中间件，
 * 插件用 `ctx.scripts` 装载 / 调用 / 卸载自己的脚本。
 *
 * 模型：
 * - owner = 插件 manifest id；脚本、模块、outbox、日志、统计都按 owner 隔离。
 * - 每个脚本一个 lua_State，state_lock 串行化调用；不同脚本可并行。
 * - 脚本只能看到 base/table/string/math/utf8/coroutine；io/os/package/debug 不打开，
 *   dofile/loadfile 被移除，require 只读 owner 的模块表。
 * - 脚本不回调 Kotlin：日志、指标、消息先写 C 内部结构，由 Host drain。
 *
 * 线程模型：所有入口都在调用方线程同步执行；C 不创建线程。
 */

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "keel_abi.h"
#include "keel_platform.h"
#include "keel_lua_prelude.h"

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#define LUA_CAP_ID "script.lua"
#define LUA_CAP_PROVIDES "lua"
#define LUA_CAP_VERSION "0.1.0"

#define LUA_DEFAULT_MAX_SCRIPT 262144u
#define LUA_DEFAULT_MAX_MODULES 64u
#define LUA_DEFAULT_MAX_STATE (8u * 1024u * 1024u)
#define LUA_DEFAULT_MAX_CALL_MS 5u
#define LUA_DEFAULT_MAX_OUTBOX 1024u
#define LUA_MAX_VALUE_JSON 16384u
#define LUA_MAX_LOG_ENTRIES 512u
#define LUA_MAX_SHARED 256u

typedef struct OutboxMsg {
    char *owner;
    char *script;
    char *target;
    char *channel;
    char *payload;
    struct OutboxMsg *next;
} OutboxMsg;

typedef struct LogEntry {
    char *owner;
    int level;
    char *message;
    struct LogEntry *next;
} LogEntry;

typedef struct Metric {
    char *name;
    double value;
    struct Metric *next;
} Metric;

typedef struct SharedEntry {
    char *key;
    double value;
    uint64_t expires_ms;
    struct SharedEntry *next;
} SharedEntry;

typedef struct Module {
    char *name;
    char *source;
    uint32_t len;
    struct Module *next;
} Module;

typedef struct Script Script;
typedef struct Owner Owner;

typedef struct Instance {
    KeelScriptApi api;
    KeelScriptConfig cfg;
    Owner *owners;
    keel_mutex_t lock;
    uint64_t next_handle;
} Instance;

typedef struct Extras {
    Script *script;
    uint64_t used;
    uint64_t limit;
} Extras;

struct Script {
    uint64_t handle;
    char *name;
    char *source;
    uint32_t source_len;
    uint64_t generation;
    uint64_t loaded_at_ms;
    int dead;
    int refs;
    lua_State *state;
    int json_ref;
    uint64_t deadline_ms;
    uint64_t calls;
    uint64_t errors;
    uint64_t timeouts;
    keel_mutex_t state_lock;
    Owner *owner;
    Script *next;
};

struct Owner {
    Instance *inst;
    char *id;
    Script *scripts;
    Module *modules;
    OutboxMsg *outbox_head;
    OutboxMsg *outbox_tail;
    uint32_t outbox_count;
    uint32_t outbox_drops;
    LogEntry *log_head;
    LogEntry *log_tail;
    uint32_t log_count;
    Metric *metrics;
    SharedEntry *shared;
    uint32_t shared_count;
    uint32_t script_count;
    uint32_t module_count;
    uint64_t calls;
    uint64_t errors;
    uint64_t timeouts;
    int retired;
    /** unload_owner 后仍有在途脚本引用；归零时释放 owner。 */
    uint32_t live_refs;
    Owner *next;
};

/* ---------------------------------------------------------------- 基础工具 */

static char *xstrdup(const char *s) {
    if (!s) return NULL;
    size_t n = strlen(s);
    char *copy = (char *) malloc(n + 1);
    if (!copy) return NULL;
    memcpy(copy, s, n + 1);
    return copy;
}

static char *xstrndup(const char *s, size_t n) {
    char *copy = (char *) malloc(n + 1);
    if (!copy) return NULL;
    if (n > 0 && s) memcpy(copy, s, n);
    copy[n] = '\0';
    return copy;
}

typedef struct SB {
    char *data;
    size_t len;
    size_t cap;
} SB;

static void sb_putn(SB *sb, const char *text, size_t n) {
    if (sb->len + n + 1 > sb->cap) {
        size_t cap = sb->cap ? sb->cap : 128;
        while (cap < sb->len + n + 1) cap *= 2;
        char *next = (char *) realloc(sb->data, cap);
        if (!next) return;
        sb->data = next;
        sb->cap = cap;
    }
    if (n > 0) memcpy(sb->data + sb->len, text, n);
    sb->len += n;
    sb->data[sb->len] = '\0';
}

static void sb_puts(SB *sb, const char *text) {
    if (text) sb_putn(sb, text, strlen(text));
}

static void sb_putc(SB *sb, char ch) {
    sb_putn(sb, &ch, 1);
}

static void sb_json_string(SB *sb, const char *text) {
    static const char hex[] = "0123456789abcdef";
    sb_putc(sb, '"');
    if (text) {
        for (const unsigned char *p = (const unsigned char *) text; *p; p++) {
            unsigned char c = *p;
            switch (c) {
                case '"': sb_puts(sb, "\\\""); break;
                case '\\': sb_puts(sb, "\\\\"); break;
                case '\n': sb_puts(sb, "\\n"); break;
                case '\r': sb_puts(sb, "\\r"); break;
                case '\t': sb_puts(sb, "\\t"); break;
                default:
                    if (c < 0x20) {
                        char buf[7];
                        buf[0] = '\\';
                        buf[1] = 'u';
                        buf[2] = '0';
                        buf[3] = '0';
                        buf[4] = hex[(c >> 4) & 0xF];
                        buf[5] = hex[c & 0xF];
                        buf[6] = '\0';
                        sb_puts(sb, buf);
                    } else {
                        sb_putc(sb, (char) c);
                    }
            }
        }
    }
    sb_putc(sb, '"');
}

static char *sb_take(SB *sb, uint32_t *out_len) {
    if (!sb->data) {
        sb->data = xstrdup("");
        if (!sb->data) return NULL;
    }
    if (out_len) *out_len = (uint32_t) sb->len;
    return sb->data;
}

static void sb_uint(SB *sb, uint64_t value) {
    char buf[32];
    snprintf(buf, sizeof(buf), "%llu", (unsigned long long) value);
    sb_puts(sb, buf);
}

static void sb_double(SB *sb, double value) {
    char buf[40];
    snprintf(buf, sizeof(buf), "%.17g", value);
    sb_puts(sb, buf);
}

/* ---------------------------------------------------------------- owner / script */

static Owner *owner_find(Instance *inst, const char *id) {
    for (Owner *owner = inst->owners; owner; owner = owner->next) {
        if (owner->retired) continue;
        if (strcmp(owner->id, id) == 0) return owner;
    }
    return NULL;
}

static Owner *owner_get(Instance *inst, const char *id) {
    Owner *owner = owner_find(inst, id);
    if (owner) return owner;
    owner = (Owner *) calloc(1, sizeof(Owner));
    if (!owner) return NULL;
    owner->inst = inst;
    owner->id = xstrdup(id);
    if (!owner->id) {
        free(owner);
        return NULL;
    }
    owner->next = inst->owners;
    inst->owners = owner;
    return owner;
}

static void script_free(Script *script) {
    if (!script) return;
    if (script->state) {
        Extras *extras = *(Extras **) lua_getextraspace(script->state);
        lua_close(script->state);
        free(extras);
        script->state = NULL;
    }
    keel_mutex_destroy(&script->state_lock);
    free(script->name);
    free(script->source);
    free(script);
}

/* 只在 refs == 0 且已 dead 时调用。 */
static void script_destroy(Script *script) {
    script_free(script);
}

static Script *script_acquire(Instance *inst, const char *owner_id, uint64_t handle) {
    keel_mutex_lock(&inst->lock);
    Owner *owner = owner_find(inst, owner_id);
    Script *script = owner ? owner->scripts : NULL;
    while (script && script->handle != handle) script = script->next;
    if (script && !script->dead) {
        script->refs++;
    } else {
        script = NULL;
    }
    keel_mutex_unlock(&inst->lock);
    return script;
}

static void owner_free(Owner *owner) {
    if (!owner) return;
    Module *module = owner->modules;
    while (module) {
        Module *next = module->next;
        free(module->name);
        free(module->source);
        free(module);
        module = next;
    }
    OutboxMsg *msg = owner->outbox_head;
    while (msg) {
        OutboxMsg *next = msg->next;
        free(msg->owner);
        free(msg->script);
        free(msg->target);
        free(msg->channel);
        free(msg->payload);
        free(msg);
        msg = next;
    }
    LogEntry *log = owner->log_head;
    while (log) {
        LogEntry *next = log->next;
        free(log->owner);
        free(log->message);
        free(log);
        log = next;
    }
    Metric *metric = owner->metrics;
    while (metric) {
        Metric *next = metric->next;
        free(metric->name);
        free(metric);
        metric = next;
    }
    SharedEntry *shared = owner->shared;
    while (shared) {
        SharedEntry *next = shared->next;
        free(shared->key);
        free(shared);
        shared = next;
    }
    free(owner->id);
    free(owner);
}

static void script_release(Instance *inst, Script *script) {
    Script *destroy = NULL;
    Owner *free_owner = NULL;
    keel_mutex_lock(&inst->lock);
    if (script->refs > 0) script->refs--;
    if (script->dead && script->refs == 0) {
        destroy = script;
        Owner *owner = script->owner;
        if (owner && owner->retired) {
            if (owner->live_refs > 0) owner->live_refs--;
            if (owner->live_refs == 0) {
                Owner **link = &inst->owners;
                while (*link && *link != owner) link = &(*link)->next;
                if (*link) *link = owner->next;
                owner->next = NULL;
                free_owner = owner;
            }
        }
    }
    keel_mutex_unlock(&inst->lock);
    if (destroy) script_destroy(destroy);
    if (free_owner) owner_free(free_owner);
}

/* ---------------------------------------------------------------- 内部日志 / 指标 / shared */

static void owner_log(Owner *owner, int level, const char *message) {
    if (!owner || owner->retired) return;
    Instance *inst = owner->inst;
    LogEntry *entry = (LogEntry *) calloc(1, sizeof(LogEntry));
    if (!entry) return;
    entry->owner = xstrdup(owner->id);
    entry->message = xstrdup(message ? message : "");
    entry->level = level;
    if (!entry->owner || !entry->message) {
        free(entry->owner);
        free(entry->message);
        free(entry);
        return;
    }
    keel_mutex_lock(&inst->lock);
    if (owner->retired) {
        keel_mutex_unlock(&inst->lock);
        free(entry->owner);
        free(entry->message);
        free(entry);
        return;
    }
    if (owner->log_tail) {
        owner->log_tail->next = entry;
    } else {
        owner->log_head = entry;
    }
    owner->log_tail = entry;
    owner->log_count++;
    while (owner->log_count > LUA_MAX_LOG_ENTRIES && owner->log_head) {
        LogEntry *old = owner->log_head;
        owner->log_head = old->next;
        if (!owner->log_head) owner->log_tail = NULL;
        owner->log_count--;
        free(old->owner);
        free(old->message);
        free(old);
    }
    keel_mutex_unlock(&inst->lock);
}

static void owner_metric_add(Owner *owner, const char *name, double delta) {
    if (!owner || owner->retired) return;
    Instance *inst = owner->inst;
    keel_mutex_lock(&inst->lock);
    if (owner->retired) {
        keel_mutex_unlock(&inst->lock);
        return;
    }
    Metric *metric = owner->metrics;
    while (metric && strcmp(metric->name, name) != 0) metric = metric->next;
    if (!metric) {
        metric = (Metric *) calloc(1, sizeof(Metric));
        if (metric) {
            metric->name = xstrdup(name);
            metric->next = owner->metrics;
            owner->metrics = metric;
        }
    }
    if (metric) metric->value += delta;
    keel_mutex_unlock(&inst->lock);
}

static SharedEntry *shared_find(Owner *owner, const char *key, int remove_expired) {
    SharedEntry **link = &owner->shared;
    while (*link) {
        SharedEntry *entry = *link;
        if (entry->expires_ms != 0 && entry->expires_ms <= keel_now_ms()) {
            *link = entry->next;
            owner->shared_count--;
            free(entry->key);
            free(entry);
            continue;
        }
        if (strcmp(entry->key, key) == 0) return entry;
        link = &entry->next;
    }
    (void) remove_expired;
    return NULL;
}

static int shared_set(Owner *owner, const char *key, int has_value, double value, uint32_t ttl_seconds) {
    Instance *inst = owner->inst;
    int ok = 1;
    keel_mutex_lock(&inst->lock);
    SharedEntry *entry = shared_find(owner, key, 1);
    if (!has_value) {
        if (entry) {
            SharedEntry **link = &owner->shared;
            while (*link && *link != entry) link = &(*link)->next;
            if (*link) *link = entry->next;
            owner->shared_count--;
            free(entry->key);
            free(entry);
        }
        keel_mutex_unlock(&inst->lock);
        return 1;
    }
    if (!entry) {
        if (owner->shared_count >= LUA_MAX_SHARED) {
            /* 简单淘汰：先清理过期项，仍满则拒绝 */
            shared_find(owner, "\x01__none__", 1);
        }
        entry = (SharedEntry *) calloc(1, sizeof(SharedEntry));
        if (!entry) {
            keel_mutex_unlock(&inst->lock);
            return 0;
        }
        entry->key = xstrdup(key);
        entry->next = owner->shared;
        owner->shared = entry;
        owner->shared_count++;
    }
    entry->value = value;
    entry->expires_ms = ttl_seconds ? keel_now_ms() + (uint64_t) ttl_seconds * 1000ull : 0;
    keel_mutex_unlock(&inst->lock);
    return ok;
}

/* ---------------------------------------------------------------- Lua 环境 */

static void *lua_alloc(void *ud, void *ptr, size_t osize, size_t nsize) {
    Extras *extras = (Extras *) ud;
    if (nsize == 0) {
        if (ptr) {
            if (extras->used >= osize) extras->used -= osize; else extras->used = 0;
            free(ptr);
        }
        return NULL;
    }
    uint64_t base = ptr ? osize : 0;
    uint64_t next_used = extras->used - base + nsize;
    if (extras->limit != 0 && next_used > extras->limit) return NULL;
    void *next = realloc(ptr, nsize);
    if (next) extras->used = next_used;
    return next;
}

static Extras *extras_of(lua_State *L) {
    return *(Extras **) lua_getextraspace(L);
}

static void timeout_hook(lua_State *L, lua_Debug *ar) {
    (void) ar;
    Extras *extras = extras_of(L);
    Script *script = extras ? extras->script : NULL;
    if (script && script->deadline_ms != 0 && keel_now_ms() > script->deadline_ms) {
        luaL_error(L, "script timeout");
    }
}

static Owner *upvalue_owner(lua_State *L) {
    return (Owner *) lua_touserdata(L, lua_upvalueindex(1));
}

static int l_module_source(lua_State *L) {
    Owner *owner = upvalue_owner(L);
    const char *name = luaL_checkstring(L, 1);
    if (!owner || owner->retired) {
        lua_pushnil(L);
        return 1;
    }
    Instance *inst = owner->inst;
    keel_mutex_lock(&inst->lock);
    Module *module = owner->modules;
    while (module && strcmp(module->name, name) != 0) module = module->next;
    if (module) {
        lua_pushlstring(L, module->source, module->len);
    } else {
        lua_pushnil(L);
    }
    keel_mutex_unlock(&inst->lock);
    return 1;
}

static int l_log_generic(lua_State *L, int level) {
    Owner *owner = upvalue_owner(L);
    size_t len = 0;
    const char *text = luaL_tolstring(L, 1, &len);
    owner_log(owner, level, text ? text : "");
    (void) len;
    lua_pop(L, 1);
    return 0;
}

static int l_log_trace(lua_State *L) { return l_log_generic(L, 0); }
static int l_log_debug(lua_State *L) { return l_log_generic(L, 1); }
static int l_log_info(lua_State *L) { return l_log_generic(L, 2); }
static int l_log_warn(lua_State *L) { return l_log_generic(L, 3); }
static int l_log_error(lua_State *L) { return l_log_generic(L, 4); }

static int l_metrics_inc(lua_State *L) {
    Owner *owner = upvalue_owner(L);
    const char *name = luaL_checkstring(L, 1);
    double delta = luaL_optnumber(L, 2, 1.0);
    owner_metric_add(owner, name, delta);
    return 0;
}

static int l_shared_get(lua_State *L) {
    Owner *owner = upvalue_owner(L);
    const char *key = luaL_checkstring(L, 1);
    if (!owner || owner->retired) {
        lua_pushnil(L);
        return 1;
    }
    Instance *inst = owner->inst;
    keel_mutex_lock(&inst->lock);
    SharedEntry *entry = shared_find(owner, key, 1);
    if (entry) lua_pushnumber(L, entry->value); else lua_pushnil(L);
    keel_mutex_unlock(&inst->lock);
    return 1;
}

static int l_shared_set(lua_State *L) {
    Owner *owner = upvalue_owner(L);
    const char *key = luaL_checkstring(L, 1);
    int has_value = !lua_isnil(L, 2);
    double value = has_value ? luaL_checknumber(L, 2) : 0;
    uint32_t ttl = (uint32_t) luaL_optinteger(L, 3, 0);
    if (owner && !owner->retired) shared_set(owner, key, has_value, value, ttl);
    return 0;
}

static int l_shared_incr(lua_State *L) {
    Owner *owner = upvalue_owner(L);
    const char *key = luaL_checkstring(L, 1);
    double delta = luaL_optnumber(L, 2, 1.0);
    uint32_t ttl = (uint32_t) luaL_optinteger(L, 3, 0);
    double result = delta;
    if (owner && !owner->retired) {
        Instance *inst = owner->inst;
        keel_mutex_lock(&inst->lock);
        SharedEntry *entry = shared_find(owner, key, 1);
        if (!entry) {
            if (owner->shared_count >= LUA_MAX_SHARED) {
                keel_mutex_unlock(&inst->lock);
                lua_pushnumber(L, delta);
                return 1;
            }
            entry = (SharedEntry *) calloc(1, sizeof(SharedEntry));
            if (entry) {
                entry->key = xstrdup(key);
                entry->next = owner->shared;
                owner->shared = entry;
                owner->shared_count++;
            }
        }
        if (entry) {
            entry->value += delta;
            entry->expires_ms = ttl ? keel_now_ms() + (uint64_t) ttl * 1000ull : 0;
            result = entry->value;
        }
        keel_mutex_unlock(&inst->lock);
    }
    lua_pushnumber(L, result);
    return 1;
}

static char *json_encode_value(lua_State *L, Script *script, int index) {
    int absolute = lua_absindex(L, index);
    if (script->json_ref == LUA_NOREF) return xstrdup("null");
    lua_rawgeti(L, LUA_REGISTRYINDEX, script->json_ref);
    lua_getfield(L, -1, "encode");
    lua_pushvalue(L, absolute);
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        lua_pop(L, 2);
        return xstrdup("null");
    }
    size_t len = 0;
    const char *text = lua_tolstring(L, -1, &len);
    char *copy = xstrndup(text ? text : "null", text ? len : 4);
    lua_pop(L, 2);
    return copy;
}

static int json_decode_push(lua_State *L, Script *script, const char *text) {
    if (script->json_ref == LUA_NOREF) return 0;
    lua_rawgeti(L, LUA_REGISTRYINDEX, script->json_ref);
    lua_getfield(L, -1, "decode");
    lua_pushstring(L, text && *text ? text : "null");
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        lua_pop(L, 2);
        return 0;
    }
    lua_remove(L, -2);
    return 1;
}

static int l_msg_post(lua_State *L) {
    Owner *owner = upvalue_owner(L);
    Script *script = (Script *) lua_touserdata(L, lua_upvalueindex(2));
    const char *target = luaL_checkstring(L, 1);
    const char *channel = luaL_optstring(L, 2, "default");
    if (!owner || owner->retired || !script) {
        lua_pushboolean(L, 0);
        return 1;
    }
    char *payload = json_encode_value(L, script, 3);
    if (!payload) payload = xstrdup("null");
    size_t payload_len = payload ? strlen(payload) : 4;
    int ok = 0;
    if (payload && payload_len <= LUA_MAX_VALUE_JSON) {
        OutboxMsg *msg = (OutboxMsg *) calloc(1, sizeof(OutboxMsg));
        if (msg) {
            msg->owner = xstrdup(owner->id);
            msg->script = xstrdup(script->name);
            msg->target = xstrdup(target);
            msg->channel = xstrdup(channel ? channel : "default");
            msg->payload = payload;
            payload = NULL;
            if (msg->owner && msg->script && msg->target && msg->channel && msg->payload) {
                Instance *inst = owner->inst;
                keel_mutex_lock(&inst->lock);
                if (!owner->retired && owner->outbox_count < inst->cfg.max_outbox) {
                    if (owner->outbox_tail) owner->outbox_tail->next = msg;
                    else owner->outbox_head = msg;
                    owner->outbox_tail = msg;
                    owner->outbox_count++;
                    ok = 1;
                } else {
                    owner->outbox_drops++;
                }
                keel_mutex_unlock(&inst->lock);
            }
            if (!ok) {
                free(msg->owner);
                free(msg->script);
                free(msg->target);
                free(msg->channel);
                free(msg->payload);
                free(msg);
            }
        }
    }
    free(payload);
    lua_pushboolean(L, ok);
    return 1;
}

static void set_closure(lua_State *L, const char *name, lua_CFunction fn, Owner *owner, Script *script) {
    lua_pushlightuserdata(L, owner);
    if (script) {
        lua_pushlightuserdata(L, script);
        lua_pushcclosure(L, fn, 2);
    } else {
        lua_pushcclosure(L, fn, 1);
    }
    lua_setfield(L, -2, name);
}

static void register_env(lua_State *L, Script *script) {
    Owner *owner = script->owner;

    lua_newtable(L);
    set_closure(L, "trace", l_log_trace, owner, NULL);
    set_closure(L, "debug", l_log_debug, owner, NULL);
    set_closure(L, "info", l_log_info, owner, NULL);
    set_closure(L, "warn", l_log_warn, owner, NULL);
    set_closure(L, "error", l_log_error, owner, NULL);
    lua_setglobal(L, "log");

    lua_newtable(L);
    set_closure(L, "inc", l_metrics_inc, owner, NULL);
    lua_setglobal(L, "metrics");

    lua_newtable(L);
    set_closure(L, "get", l_shared_get, owner, NULL);
    set_closure(L, "set", l_shared_set, owner, NULL);
    set_closure(L, "incr", l_shared_incr, owner, NULL);
    lua_setglobal(L, "shared");

    lua_newtable(L);
    set_closure(L, "post", l_msg_post, owner, script);
    lua_setglobal(L, "msg");

    lua_pushlightuserdata(L, owner);
    lua_pushcclosure(L, l_module_source, 1);
    lua_setglobal(L, "__keel_module");
}

static int run_chunk(lua_State *L, const char *source, size_t len, const char *name, char **error) {
    if (luaL_loadbuffer(L, source, len, name) != LUA_OK) {
        const char *message = lua_tostring(L, -1);
        *error = xstrdup(message ? message : "load error");
        lua_pop(L, 1);
        return -1;
    }
    if (lua_pcall(L, 0, 0, 0) != LUA_OK) {
        const char *message = lua_tostring(L, -1);
        *error = xstrdup(message ? message : "runtime error");
        lua_pop(L, 1);
        return -1;
    }
    return 0;
}

/** 创建并初始化 state；失败时返回错误消息（malloc）。 */
static char *ensure_state(Script *script) {
    if (script->state) return NULL;

    Extras *extras = (Extras *) calloc(1, sizeof(Extras));
    if (!extras) return xstrdup("out of memory");
    extras->script = script;
    extras->limit = script->owner->inst->cfg.max_state_bytes;

    lua_State *L = lua_newstate(lua_alloc, extras);
    if (!L) {
        free(extras);
        return xstrdup("cannot create lua state");
    }
    *(Extras **) lua_getextraspace(L) = extras;

    luaL_requiref(L, "_G", luaopen_base, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_TABLIBNAME, luaopen_table, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_STRLIBNAME, luaopen_string, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_MATHLIBNAME, luaopen_math, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_UTF8LIBNAME, luaopen_utf8, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_COLIBNAME, luaopen_coroutine, 1);
    lua_pop(L, 1);

    /* 沙箱：base 自带的文件入口必须去掉；io/os/package/debug 没有打开 */
    lua_pushnil(L);
    lua_setglobal(L, "dofile");
    lua_pushnil(L);
    lua_setglobal(L, "loadfile");

    register_env(L, script);

    char *error = NULL;
    if (luaL_loadbuffer(L, KEEL_LUA_JSON, sizeof(KEEL_LUA_JSON) - 1, "@json.lua") != LUA_OK) {
        const char *message = lua_tostring(L, -1);
        error = xstrdup(message ? message : "json.lua load error");
    } else if (lua_pcall(L, 0, 1, 0) != LUA_OK) {
        const char *message = lua_tostring(L, -1);
        error = xstrdup(message ? message : "json.lua runtime error");
    }
    if (error) {
        lua_close(L);
        free(extras);
        return error;
    }
    /* JSON chunk 的返回值（模块表）在栈顶 */
    script->json_ref = luaL_ref(L, LUA_REGISTRYINDEX);
    lua_rawgeti(L, LUA_REGISTRYINDEX, script->json_ref);
    lua_setglobal(L, "json");

    if (run_chunk(L, KEEL_LUA_PRELUDE, sizeof(KEEL_LUA_PRELUDE) - 1, "@prelude.lua", &error) != 0) {
        lua_close(L);
        free(extras);
        return error;
    }
    if (run_chunk(L, script->source, script->source_len, script->name, &error) != 0) {
        lua_close(L);
        free(extras);
        return error;
    }

    script->state = L;
    return NULL;
}

/* ---------------------------------------------------------------- 入口实现 */

static void owner_script_unlink(Owner *owner, Script *script) {
    Script **link = &owner->scripts;
    while (*link && *link != script) link = &(*link)->next;
    if (*link) *link = script->next;
    script->next = NULL;
}

static int32_t api_load_script(void *instance, const char *owner_id,
                               const char *name, const char *source,
                               uint32_t source_len, uint64_t *out_handle) {
    Instance *inst = (Instance *) instance;
    if (!inst || !owner_id || !name || !source) return KEEL_ERR_INVALID;
    if (source_len > inst->cfg.max_script_bytes) return KEEL_ERR_INVALID;

    keel_mutex_lock(&inst->lock);
    Owner *owner = owner_get(inst, owner_id);
    if (!owner) {
        keel_mutex_unlock(&inst->lock);
        return KEEL_ERR_FAILED;
    }
    if (owner->script_count >= inst->cfg.max_modules) {
        keel_mutex_unlock(&inst->lock);
        return KEEL_ERR_FULL;
    }
    keel_mutex_unlock(&inst->lock);

    Script *script = (Script *) calloc(1, sizeof(Script));
    if (!script) return KEEL_ERR_FAILED;
    script->owner = owner;
    script->name = xstrdup(name);
    script->source = xstrndup(source, source_len);
    script->source_len = source_len;
    script->loaded_at_ms = keel_now_ms();
    script->json_ref = LUA_NOREF;
    keel_mutex_init(&script->state_lock);
    if (!script->name || !script->source) {
        script_free(script);
        return KEEL_ERR_FAILED;
    }

    char *error = ensure_state(script);
    if (error) {
        owner_log(owner, 4, error);
        free(error);
        script_free(script);
        return KEEL_ERR_FAILED;
    }

    Script *replaced = NULL;
    keel_mutex_lock(&inst->lock);
    if (owner->retired) {
        keel_mutex_unlock(&inst->lock);
        script_destroy(script);
        return KEEL_ERR_CLOSED;
    }
    for (Script *old = owner->scripts; old; old = old->next) {
        if (strcmp(old->name, name) == 0) {
            replaced = old;
            break;
        }
    }
    if (replaced) {
        owner_script_unlink(owner, replaced);
        replaced->dead = 1;
        owner->script_count--;
    }
    script->handle = ++inst->next_handle;
    script->generation = script->handle;
    script->next = owner->scripts;
    owner->scripts = script;
    owner->script_count++;
    int destroy_replaced = replaced && replaced->refs == 0;
    keel_mutex_unlock(&inst->lock);

    if (destroy_replaced) script_destroy(replaced);
    if (out_handle) *out_handle = script->handle;
    return KEEL_OK;
}

static int32_t api_load_module(void *instance, const char *owner_id,
                               const char *name, const char *source,
                               uint32_t source_len) {
    Instance *inst = (Instance *) instance;
    if (!inst || !owner_id || !name || !source) return KEEL_ERR_INVALID;
    if (source_len > inst->cfg.max_script_bytes) return KEEL_ERR_INVALID;

    keel_mutex_lock(&inst->lock);
    Owner *owner = owner_get(inst, owner_id);
    if (!owner || owner->retired) {
        keel_mutex_unlock(&inst->lock);
        return owner ? KEEL_ERR_CLOSED : KEEL_ERR_FAILED;
    }
    Module *module = owner->modules;
    while (module && strcmp(module->name, name) != 0) module = module->next;
    if (!module) {
        if (owner->module_count >= inst->cfg.max_modules) {
            keel_mutex_unlock(&inst->lock);
            return KEEL_ERR_FULL;
        }
        module = (Module *) calloc(1, sizeof(Module));
        if (!module) {
            keel_mutex_unlock(&inst->lock);
            return KEEL_ERR_FAILED;
        }
        module->name = xstrdup(name);
        module->next = owner->modules;
        owner->modules = module;
        owner->module_count++;
    }
    char *copy = xstrndup(source, source_len);
    if (!copy || !module->name) {
        keel_mutex_unlock(&inst->lock);
        free(copy);
        return KEEL_ERR_FAILED;
    }
    free(module->source);
    module->source = copy;
    module->len = source_len;
    keel_mutex_unlock(&inst->lock);
    return KEEL_OK;
}

static int32_t api_unload_script(void *instance, const char *owner_id, uint64_t handle) {
    Instance *inst = (Instance *) instance;
    if (!inst || !owner_id) return KEEL_ERR_INVALID;
    Script *destroy = NULL;
    keel_mutex_lock(&inst->lock);
    Owner *owner = owner_find(inst, owner_id);
    Script *script = owner ? owner->scripts : NULL;
    while (script && script->handle != handle) script = script->next;
    if (!script) {
        keel_mutex_unlock(&inst->lock);
        return KEEL_ERR_INVALID;
    }
    owner_script_unlink(owner, script);
    script->dead = 1;
    owner->script_count--;
    if (script->refs == 0) destroy = script;
    keel_mutex_unlock(&inst->lock);
    if (destroy) script_destroy(destroy);
    return KEEL_OK;
}

static int32_t api_list_scripts(void *instance, const char *owner_id,
                                char **out_json, uint32_t *out_len) {
    Instance *inst = (Instance *) instance;
    if (!inst || !owner_id || !out_json) return KEEL_ERR_INVALID;
    *out_json = NULL;
    if (out_len) *out_len = 0;

    SB sb = {0};
    sb_putc(&sb, '[');
    keel_mutex_lock(&inst->lock);
    Owner *owner = owner_find(inst, owner_id);
    int first = 1;
    for (Script *script = owner ? owner->scripts : NULL; script; script = script->next) {
        if (script->dead) continue;
        if (!first) sb_putc(&sb, ',');
        first = 0;
        sb_puts(&sb, "{\"handle\":");
        sb_uint(&sb, script->handle);
        sb_puts(&sb, ",\"name\":");
        sb_json_string(&sb, script->name);
        sb_puts(&sb, ",\"generation\":");
        sb_uint(&sb, script->generation);
        sb_puts(&sb, ",\"sizeBytes\":");
        sb_uint(&sb, script->source_len);
        sb_puts(&sb, ",\"loadedAtMs\":");
        sb_uint(&sb, script->loaded_at_ms);
        sb_putc(&sb, '}');
    }
    keel_mutex_unlock(&inst->lock);
    sb_putc(&sb, ']');
    *out_json = sb_take(&sb, out_len);
    return *out_json ? KEEL_OK : KEEL_ERR_FAILED;
}

static int traceback_handler(lua_State *L) {
    const char *message = lua_tostring(L, 1);
    if (message) {
        luaL_traceback(L, L, message, 1);
    } else {
        lua_pushliteral(L, "(no error)");
    }
    return 1;
}

static void record_call(Instance *inst, Script *script, int ok, int timeout) {
    keel_mutex_lock(&inst->lock);
    script->calls++;
    if (!ok) script->errors++;
    if (timeout) script->timeouts++;
    Owner *owner = script->owner;
    if (owner) {
        owner->calls++;
        if (!ok) owner->errors++;
        if (timeout) owner->timeouts++;
    }
    keel_mutex_unlock(&inst->lock);
}

static int32_t api_invoke(void *instance, const char *owner_id, uint64_t handle,
                          const char *function,
                          const char *args_json, uint32_t args_len,
                          char **out_json, uint32_t *out_len) {
    Instance *inst = (Instance *) instance;
    if (out_json) *out_json = NULL;
    if (out_len) *out_len = 0;
    if (!inst || !owner_id) return KEEL_ERR_INVALID;

    Script *script = script_acquire(inst, owner_id, handle);
    if (!script) return KEEL_ERR_INVALID;

    int32_t status = KEEL_OK;
    int timeout = 0;
    char *error_text = NULL;

    (void) args_len;
    keel_mutex_lock(&script->state_lock);
    if (script->dead) {
        status = KEEL_ERR_CLOSED;
        goto done;
    }
    {
        char *state_error = ensure_state(script);
        if (state_error) {
            error_text = state_error;
            status = KEEL_ERR_FAILED;
            goto done;
        }
    }

    {
        lua_State *L = script->state;
        uint32_t limit = inst->cfg.max_call_millis;
        script->deadline_ms = keel_now_ms() + (limit ? limit : LUA_DEFAULT_MAX_CALL_MS);
        lua_sethook(L, timeout_hook, LUA_MASKCOUNT, 10000);

        lua_pushcfunction(L, traceback_handler);
        int handler = lua_gettop(L);

        const char *name = (function && *function) ? function : "handle";
        int is_function = 0;
        if (lua_getglobal(L, name) == LUA_TFUNCTION) {
            is_function = 1;
        } else {
            lua_pushfstring(L, "script function not found: %s", name);
        }

        if (is_function) {
            if (!json_decode_push(L, script, args_json)) lua_pushnil(L);
            if (lua_pcall(L, 1, 1, handler) != LUA_OK) {
                const char *message = lua_tostring(L, -1);
                error_text = xstrdup(message ? message : "script error");
                if (error_text && strstr(error_text, "script timeout")) timeout = 1;
                status = KEEL_ERR_FAILED;
                lua_settop(L, handler - 1);
            } else {
                if (lua_isnil(L, -1)) {
                    if (out_len) *out_len = 0;
                } else {
                    char *encoded = json_encode_value(L, script, -1);
                    if (encoded && out_json) {
                        *out_json = encoded;
                        if (out_len) *out_len = (uint32_t) strlen(encoded);
                    } else {
                        free(encoded);
                        status = KEEL_ERR_FAILED;
                    }
                }
                lua_settop(L, handler - 1);
            }
        } else {
            const char *message = lua_tostring(L, -1);
            error_text = xstrdup(message ? message : "function not found");
            status = KEEL_ERR_FAILED;
            lua_settop(L, handler - 1);
        }
        lua_sethook(L, NULL, 0, 0);
    }

done:
    script->deadline_ms = 0;
    keel_mutex_unlock(&script->state_lock);

    record_call(inst, script, status == KEEL_OK, timeout);
    if (status != KEEL_OK) {
        owner_log(script->owner, 4, error_text ? error_text : "script call failed");
        if (out_json && error_text) {
            SB sb = {0};
            sb_json_string(&sb, error_text);
            *out_json = sb_take(&sb, out_len);
        }
    }
    free(error_text);
    script_release(inst, script);
    return status;
}

static int32_t api_post(void *instance, const char *owner_id, uint64_t handle,
                        const char *target, const char *channel,
                        const char *payload_json, uint32_t payload_len) {
    Instance *inst = (Instance *) instance;
    if (!inst || !owner_id || !target || !channel) return KEEL_ERR_INVALID;
    if (payload_len > LUA_MAX_VALUE_JSON) return KEEL_ERR_INVALID;

    char *script_name = NULL;
    Script *script = script_acquire(inst, owner_id, handle);
    if (script) {
        script_name = xstrdup(script->name);
        script_release(inst, script);
    }

    OutboxMsg *msg = (OutboxMsg *) calloc(1, sizeof(OutboxMsg));
    if (!msg) {
        free(script_name);
        return KEEL_ERR_FAILED;
    }
    msg->owner = xstrdup(owner_id);
    msg->script = script_name;
    msg->target = xstrdup(target);
    msg->channel = xstrdup(channel);
    {
        const char *payload = payload_json ? payload_json : "null";
        size_t length = payload_len ? payload_len : strlen(payload);
        msg->payload = xstrndup(payload, length);
    }
    if (!msg->owner || !msg->target || !msg->channel || !msg->payload) {
        free(msg->owner);
        free(msg->script);
        free(msg->target);
        free(msg->channel);
        free(msg->payload);
        free(msg);
        return KEEL_ERR_FAILED;
    }

    keel_mutex_lock(&inst->lock);
    Owner *owner = owner_find(inst, owner_id);
    if (!owner || owner->retired) {
        keel_mutex_unlock(&inst->lock);
        free(msg->owner);
        free(msg->script);
        free(msg->target);
        free(msg->channel);
        free(msg->payload);
        free(msg);
        return KEEL_ERR_CLOSED;
    }
    if (owner->outbox_count >= inst->cfg.max_outbox) {
        owner->outbox_drops++;
        keel_mutex_unlock(&inst->lock);
        free(msg->owner);
        free(msg->script);
        free(msg->target);
        free(msg->channel);
        free(msg->payload);
        free(msg);
        return KEEL_ERR_FULL;
    }
    if (owner->outbox_tail) owner->outbox_tail->next = msg;
    else owner->outbox_head = msg;
    owner->outbox_tail = msg;
    owner->outbox_count++;
    keel_mutex_unlock(&inst->lock);
    return KEEL_OK;
}

static int32_t api_poll_outbox(void *instance, char **out_json, uint32_t *out_len) {
    Instance *inst = (Instance *) instance;
    if (!inst || !out_json) return KEEL_ERR_INVALID;
    *out_json = NULL;
    if (out_len) *out_len = 0;

    SB sb = {0};
    sb_putc(&sb, '[');
    keel_mutex_lock(&inst->lock);
    int first = 1;
    for (Owner *owner = inst->owners; owner; owner = owner->next) {
        OutboxMsg *msg = owner->outbox_head;
        while (msg) {
            OutboxMsg *next = msg->next;
            if (!first) sb_putc(&sb, ',');
            first = 0;
            sb_puts(&sb, "{\"owner\":");
            sb_json_string(&sb, msg->owner);
            sb_puts(&sb, ",\"script\":");
            sb_json_string(&sb, msg->script);
            sb_puts(&sb, ",\"target\":");
            sb_json_string(&sb, msg->target);
            sb_puts(&sb, ",\"channel\":");
            sb_json_string(&sb, msg->channel);
            sb_puts(&sb, ",\"payload\":");
            sb_puts(&sb, msg->payload ? msg->payload : "null");
            sb_putc(&sb, '}');
            free(msg->owner);
            free(msg->script);
            free(msg->target);
            free(msg->channel);
            free(msg->payload);
            free(msg);
            msg = next;
        }
        owner->outbox_head = NULL;
        owner->outbox_tail = NULL;
        owner->outbox_count = 0;
    }
    keel_mutex_unlock(&inst->lock);
    sb_putc(&sb, ']');
    *out_json = sb_take(&sb, out_len);
    return *out_json ? KEEL_OK : KEEL_ERR_FAILED;
}

static const char *level_name(int level) {
    switch (level) {
        case 0: return "trace";
        case 1: return "debug";
        case 2: return "info";
        case 3: return "warn";
        default: return "error";
    }
}

static int32_t api_drain_logs(void *instance, char **out_json, uint32_t *out_len) {
    Instance *inst = (Instance *) instance;
    if (!inst || !out_json) return KEEL_ERR_INVALID;
    *out_json = NULL;
    if (out_len) *out_len = 0;

    SB sb = {0};
    sb_putc(&sb, '[');
    keel_mutex_lock(&inst->lock);
    int first = 1;
    for (Owner *owner = inst->owners; owner; owner = owner->next) {
        LogEntry *entry = owner->log_head;
        while (entry) {
            LogEntry *next = entry->next;
            if (!first) sb_putc(&sb, ',');
            first = 0;
            sb_puts(&sb, "{\"owner\":");
            sb_json_string(&sb, entry->owner);
            sb_puts(&sb, ",\"level\":");
            sb_json_string(&sb, level_name(entry->level));
            sb_puts(&sb, ",\"message\":");
            sb_json_string(&sb, entry->message);
            sb_putc(&sb, '}');
            free(entry->owner);
            free(entry->message);
            free(entry);
            entry = next;
        }
        owner->log_head = NULL;
        owner->log_tail = NULL;
        owner->log_count = 0;
    }
    keel_mutex_unlock(&inst->lock);
    sb_putc(&sb, ']');
    *out_json = sb_take(&sb, out_len);
    return *out_json ? KEEL_OK : KEEL_ERR_FAILED;
}

static int32_t api_stats(void *instance, const char *owner_id,
                         char **out_json, uint32_t *out_len) {
    Instance *inst = (Instance *) instance;
    if (!inst || !out_json) return KEEL_ERR_INVALID;
    *out_json = NULL;
    if (out_len) *out_len = 0;

    uint64_t calls = 0, errors = 0, timeouts = 0, scripts = 0, drops = 0;
    SB metrics = {0};
    SB sb = {0};
    sb_putc(&metrics, '{');
    int first_metric = 1;

    keel_mutex_lock(&inst->lock);
    for (Owner *owner = inst->owners; owner; owner = owner->next) {
        if (owner_id && *owner_id && strcmp(owner->id, owner_id) != 0) continue;
        calls += owner->calls;
        errors += owner->errors;
        timeouts += owner->timeouts;
        scripts += owner->script_count;
        drops += owner->outbox_drops;
        for (Metric *metric = owner->metrics; metric; metric = metric->next) {
            if (!first_metric) sb_putc(&metrics, ',');
            first_metric = 0;
            sb_json_string(&metrics, metric->name);
            sb_putc(&metrics, ':');
            sb_double(&metrics, metric->value);
        }
    }
    keel_mutex_unlock(&inst->lock);
    sb_putc(&metrics, '}');

    sb_puts(&sb, "{\"calls\":");
    sb_uint(&sb, calls);
    sb_puts(&sb, ",\"errors\":");
    sb_uint(&sb, errors);
    sb_puts(&sb, ",\"timeouts\":");
    sb_uint(&sb, timeouts);
    sb_puts(&sb, ",\"scripts\":");
    sb_uint(&sb, scripts);
    sb_puts(&sb, ",\"outboxDrops\":");
    sb_uint(&sb, drops);
    sb_puts(&sb, ",\"metrics\":");
    sb_puts(&sb, metrics.data ? metrics.data : "{}");
    sb_putc(&sb, '}');
    free(metrics.data);

    *out_json = sb_take(&sb, out_len);
    return *out_json ? KEEL_OK : KEEL_ERR_FAILED;
}

static int32_t api_unload_owner(void *instance, const char *owner_id) {
    Instance *inst = (Instance *) instance;
    if (!inst || !owner_id) return KEEL_ERR_INVALID;

    Script *destroy_list = NULL;
    Owner *owner = NULL;
    int free_now = 0;
    keel_mutex_lock(&inst->lock);
    for (Owner *candidate = inst->owners; candidate; candidate = candidate->next) {
        if (!candidate->retired && strcmp(candidate->id, owner_id) == 0) {
            owner = candidate;
            break;
        }
    }
    if (owner) {
        owner->retired = 1;
        uint32_t live = 0;
        Script *script = owner->scripts;
        owner->scripts = NULL;
        while (script) {
            Script *next = script->next;
            script->dead = 1;
            script->next = NULL;
            if (script->refs == 0) {
                script->next = destroy_list;
                destroy_list = script;
            } else {
                live++;
            }
            script = next;
        }
        owner->script_count = 0;
        owner->live_refs = live;
        /* 固定数据立即释放；retired 后脚本再写日志 / 消息会被丢弃 */
        Module *module = owner->modules;
        while (module) {
            Module *next = module->next;
            free(module->name);
            free(module->source);
            free(module);
            module = next;
        }
        owner->modules = NULL;
        owner->module_count = 0;
        OutboxMsg *msg = owner->outbox_head;
        while (msg) {
            OutboxMsg *next = msg->next;
            free(msg->owner);
            free(msg->script);
            free(msg->target);
            free(msg->channel);
            free(msg->payload);
            free(msg);
            msg = next;
        }
        owner->outbox_head = owner->outbox_tail = NULL;
        owner->outbox_count = 0;
        LogEntry *entry = owner->log_head;
        while (entry) {
            LogEntry *next = entry->next;
            free(entry->owner);
            free(entry->message);
            free(entry);
            entry = next;
        }
        owner->log_head = owner->log_tail = NULL;
        owner->log_count = 0;
        Metric *metric = owner->metrics;
        while (metric) {
            Metric *next = metric->next;
            free(metric->name);
            free(metric);
            metric = next;
        }
        owner->metrics = NULL;
        SharedEntry *shared = owner->shared;
        while (shared) {
            SharedEntry *next = shared->next;
            free(shared->key);
            free(shared);
            shared = next;
        }
        owner->shared = NULL;
        owner->shared_count = 0;
        if (live == 0) {
            Owner **link = &inst->owners;
            while (*link && *link != owner) link = &(*link)->next;
            if (*link) *link = owner->next;
            owner->next = NULL;
            free_now = 1;
        }
    }
    keel_mutex_unlock(&inst->lock);

    while (destroy_list) {
        Script *next = destroy_list->next;
        destroy_list->next = NULL;
        script_destroy(destroy_list);
        destroy_list = next;
    }
    /* 还有在途脚本时，owner 由最后一个 script_release 释放。 */
    if (free_now) owner_free(owner);
    return KEEL_OK;
}

static void api_free_result(char *json) {
    free(json);
}

/* ---------------------------------------------------------------- 能力入口 */

static int32_t keel_lua_open(const KeelHostApi *host, const void *config, uint32_t config_size,
                             void **out_instance, void **out_api) {
    (void) host;
    if (!out_instance || !out_api) return KEEL_ERR_INVALID;
    KeelScriptConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.struct_size = (uint32_t) sizeof(KeelScriptConfig);
    if (config && config_size >= sizeof(KeelScriptConfig)) {
        memcpy(&cfg, config, sizeof(cfg));
    }

    Instance *inst = (Instance *) calloc(1, sizeof(Instance));
    if (!inst) return KEEL_ERR_FAILED;
    keel_mutex_init(&inst->lock);
    inst->cfg = cfg;
    if (inst->cfg.max_script_bytes == 0) inst->cfg.max_script_bytes = LUA_DEFAULT_MAX_SCRIPT;
    if (inst->cfg.max_modules == 0) inst->cfg.max_modules = LUA_DEFAULT_MAX_MODULES;
    if (inst->cfg.max_state_bytes == 0) inst->cfg.max_state_bytes = LUA_DEFAULT_MAX_STATE;
    if (inst->cfg.max_call_millis == 0) inst->cfg.max_call_millis = LUA_DEFAULT_MAX_CALL_MS;
    if (inst->cfg.max_outbox == 0) inst->cfg.max_outbox = LUA_DEFAULT_MAX_OUTBOX;

    inst->api.abi_version = KEEL_SCRIPT_ABI_VERSION;
    inst->api.struct_size = (uint32_t) sizeof(KeelScriptApi);
    inst->api.instance = inst;
    inst->api.load_script = api_load_script;
    inst->api.load_module = api_load_module;
    inst->api.unload_script = api_unload_script;
    inst->api.list_scripts = api_list_scripts;
    inst->api.invoke = api_invoke;
    inst->api.post = api_post;
    inst->api.poll_outbox = api_poll_outbox;
    inst->api.drain_logs = api_drain_logs;
    inst->api.stats = api_stats;
    inst->api.unload_owner = api_unload_owner;
    inst->api.free_result = api_free_result;

    *out_instance = inst;
    *out_api = &inst->api;
    return KEEL_OK;
}

static void keel_lua_close(void *instance) {
    Instance *inst = (Instance *) instance;
    if (!inst) return;
    keel_mutex_lock(&inst->lock);
    Owner *owner = inst->owners;
    inst->owners = NULL;
    keel_mutex_unlock(&inst->lock);
    while (owner) {
        Owner *next = owner->next;
        Script *script = owner->scripts;
        owner->scripts = NULL;
        while (script) {
            Script *script_next = script->next;
            script_free(script);
            script = script_next;
        }
        owner_free(owner);
        owner = next;
    }
    keel_mutex_destroy(&inst->lock);
    free(inst);
}

static const KeelCapabilityDescriptor LUA_DESCRIPTOR = {
    KEEL_ABI_VERSION,
    (uint32_t) sizeof(KeelCapabilityDescriptor),
    LUA_CAP_ID,
    LUA_CAP_PROVIDES,
    LUA_CAP_VERSION,
    keel_lua_open,
    keel_lua_close,
};

KEEL_EXPORT const KeelCapabilityDescriptor *keel_capability_entry(void) {
    return &LUA_DESCRIPTOR;
}
