/*
 * Host C shim 的跨运行时句柄表。
 *
 * 句柄是一个不透明令牌（单调递增的整数转成指针），表项保存 StableRef、引用计数与
 * 拥有者 inbox。引用归零时向拥有者投递 KEEL_EVENT_DISPOSE，由拥有者在自己的
 * Worker 线程上 dispose StableRef —— 这里绝不进入 Kotlin 运行时。
 *
 * 每个二进制各带一份实现；插件通过 `KeelHostApi.handle_*` 调到的始终是 Host 这一份。
 */

#include "keel_abi.h"
#include "keel_platform.h"

#include <stdlib.h>
#include <string.h>

typedef struct KeelHandleEntry {
    uint64_t id;
    void *stable_ref;
    uint64_t owner_module;
    KeelQueue *owner_inbox;
    uint64_t refcount;
    struct KeelHandleEntry *next;
} KeelHandleEntry;

static keel_mutex_t g_handle_mutex;
static KeelHandleEntry *g_handle_head = NULL;
static uint64_t g_handle_next = 1;

static KeelHandleEntry *find_locked(uint64_t id) {
    KeelHandleEntry *entry = g_handle_head;
    while (entry) {
        if (entry->id == id) return entry;
        entry = entry->next;
    }
    return NULL;
}

static void remove_locked(KeelHandleEntry *target) {
    KeelHandleEntry **link = &g_handle_head;
    while (*link) {
        if (*link == target) {
            *link = target->next;
            return;
        }
        link = &(*link)->next;
    }
}

static KeelHandle keel_handle_new_impl(void *stable_ref, uint64_t owner_module, KeelQueue *owner_inbox) {
    if (!stable_ref) return NULL;

    KeelHandleEntry *entry = (KeelHandleEntry *)calloc(1, sizeof(KeelHandleEntry));
    if (!entry) return NULL;

    keel_mutex_lock(&g_handle_mutex);
    entry->id = g_handle_next++;
    entry->stable_ref = stable_ref;
    entry->owner_module = owner_module;
    entry->owner_inbox = owner_inbox;
    entry->refcount = 1;
    entry->next = g_handle_head;
    g_handle_head = entry;
    keel_mutex_unlock(&g_handle_mutex);

    return (KeelHandle)(uintptr_t)entry->id;
}

static void keel_handle_retain_impl(KeelHandle handle) {
    if (!handle) return;
    uint64_t id = (uint64_t)(uintptr_t)handle;

    keel_mutex_lock(&g_handle_mutex);
    KeelHandleEntry *entry = find_locked(id);
    if (entry) entry->refcount++;
    keel_mutex_unlock(&g_handle_mutex);
}

static void keel_handle_release_impl(KeelHandle handle) {
    if (!handle) return;
    uint64_t id = (uint64_t)(uintptr_t)handle;

    KeelQueue *inbox = NULL;
    uint64_t owner = 0;
    int disposed = 0;

    keel_mutex_lock(&g_handle_mutex);
    KeelHandleEntry *entry = find_locked(id);
    if (entry) {
        if (entry->refcount > 0) entry->refcount--;
        if (entry->refcount == 0) {
            inbox = entry->owner_inbox;
            owner = entry->owner_module;
            remove_locked(entry);
            disposed = 1;
        }
    }
    keel_mutex_unlock(&g_handle_mutex);

    if (!disposed) return;

    /*
     * 先投递再释放表项：拥有者只把 subject 当作令牌，不解引用指针。
     * 队列满时丢弃 DISPOSE 会泄漏 StableRef，因此这里等待一会儿。
     */
    if (inbox) {
        KeelEvent event;
        memset(&event, 0, sizeof(event));
        event.size = (uint32_t)sizeof(event);
        event.kind = KEEL_EVENT_DISPOSE;
        event.source = 0;
        event.target = owner;
        event.subject = id;
        event.status = (int32_t)KEEL_OK;
        keel_queue_push(inbox, &event, 1000u);
    }

    free(entry);
}

void keel_host_api_init_handles(KeelHostApi *api) {
    if (!api) return;
    keel_mutex_init(&g_handle_mutex);
    api->handle_new = keel_handle_new_impl;
    api->handle_retain = keel_handle_retain_impl;
    api->handle_release = keel_handle_release_impl;
}
