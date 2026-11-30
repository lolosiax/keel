#ifndef KEEL_SCRIPT_H
#define KEEL_SCRIPT_H

/*
 * 插件内嵌脚本引擎的 C 函数表。
 *
 * 定位：脚本属于原生插件，不是独立包；Host 与插件共用同一份引擎实例，
 * 由 Host 打开 `provides: ["lua"]` / `["js"]` 的能力包后挂到 KeelHostApi。
 *
 * 规则：
 * 1. 所有函数都在调用方线程上同步执行，C 侧不创建线程、不回调 Kotlin。
 * 2. `owner` 是插件 manifest id；能力包按 owner 隔离脚本、模块与 outbox。
 * 3. 入参 / 出参是 UTF-8 JSON；大 body 不进 JSON。
 * 4. 返回的 `char *` 由能力包分配，调用方用 `free_result` 归还（同一 CRT）。
 * 5. 函数返回 0 表示成功，非 0 是 KeelStatus 数值（见 keel_abi.h）。
 */

#include <stdint.h>

#define KEEL_SCRIPT_ABI_VERSION 1u

/** 单脚本源码上限、模块数、单 state 内存等配额；由 Host 在 open 时下发。 */
typedef struct KeelScriptConfig {
    uint32_t struct_size;
    uint32_t max_script_bytes;
    uint32_t max_modules;
    uint32_t max_state_bytes;
    uint32_t max_call_millis;
    uint32_t max_outbox;
} KeelScriptConfig;

typedef struct KeelScriptApi {
    uint32_t abi_version;
    uint32_t struct_size;

    /*
     * 实现方实例；调用任何函数时作为第一个参数原样传回。
     *
     * 插件只拿到函数表指针，没有单独的实例句柄，因此实例指针随函数表一起下发。
     */
    void *instance;

    /*
     * 装载 / 替换一个脚本。
     *
     * `name` 在 owner 内唯一；重复装载视为新 generation，旧 handle 的在途调用
     * 继续用旧源码完成，新调用应使用 out_handle。
     */
    int32_t (*load_script)(void *instance, const char *owner,
                           const char *name, const char *source,
                           uint32_t source_len, uint64_t *out_handle);

    /** 登记一个可被 `require(name)` 加载的模块源码；同名覆盖。 */
    int32_t (*load_module)(void *instance, const char *owner,
                           const char *name, const char *source,
                           uint32_t source_len);

    /** 卸载脚本；只标记删除，在途调用结束后回收 state。 */
    int32_t (*unload_script)(void *instance, const char *owner,
                             uint64_t handle);

    /** 列出 owner 的脚本；out_json 是 JSON 数组，见 ScriptInfo。 */
    int32_t (*list_scripts)(void *instance, const char *owner,
                            char **out_json, uint32_t *out_len);

    /*
     * 调用脚本函数。
     *
     * `function` 为空表示 "handle"；args_json 为空表示无参数。
     * 返回值的 JSON 放在 out_json；脚本返回 nil 时 out_len = 0。
     * 失败时返回非 0，out_json 是 JSON 字符串形式的错误消息（可能为空）。
     */
    int32_t (*invoke)(void *instance, const char *owner, uint64_t handle,
                      const char *function,
                      const char *args_json, uint32_t args_len,
                      char **out_json, uint32_t *out_len);

    /** 脚本 → 插件 / 其他插件；只写 outbox，由 Host 定时 drain。 */
    int32_t (*post)(void *instance, const char *owner, uint64_t handle,
                    const char *target, const char *channel,
                    const char *payload_json, uint32_t payload_len);

    /** 取走全部待转发消息；out_json 是 JSON 数组。只由 Host 调用。 */
    int32_t (*poll_outbox)(void *instance, char **out_json, uint32_t *out_len);

    /** 取走全部脚本日志；out_json 是 JSON 数组。只由 Host 调用。 */
    int32_t (*drain_logs)(void *instance, char **out_json, uint32_t *out_len);

    /** owner（或全部，owner 为空）的调用统计；out_json 是 JSON 对象。 */
    int32_t (*stats)(void *instance, const char *owner,
                     char **out_json, uint32_t *out_len);

    /** 插件停用 / 卸载：撤销 owner 的全部脚本、模块、outbox、日志与统计。 */
    int32_t (*unload_owner)(void *instance, const char *owner);

    /** 归还本函数表分配的结果字符串。 */
    void (*free_result)(char *json);
} KeelScriptApi;

#endif /* KEEL_SCRIPT_H */
