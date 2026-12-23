/*
 * keel-plugin-webview 的通用 WebView2 外壳 C ABI。
 *
 * 外壳只负责窗口、WebView2、虚拟主机资源与原始消息转发；
 * 不解析任何业务 RPC / JSON 方法，消息统一交给插件在 Kotlin 侧处理。
 */
#ifndef KEEL_WEBVIEW_H
#define KEEL_WEBVIEW_H

#include <stdint.h>

#if defined(_WIN32)
#  if defined(KEEL_WEBVIEW_BUILD)
#    define KEEL_WEBVIEW_API __declspec(dllexport)
#  else
#    define KEEL_WEBVIEW_API
#  endif
#else
#  define KEEL_WEBVIEW_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define KEEL_WEBVIEW_OK 0
#define KEEL_WEBVIEW_E_INVALID_ARG (-1)
#define KEEL_WEBVIEW_E_RUNTIME (-2)
#define KEEL_WEBVIEW_E_INIT (-3)
#define KEEL_WEBVIEW_E_WINDOW (-4)
#define KEEL_WEBVIEW_E_ALREADY_RUNNING (-5)
#define KEEL_WEBVIEW_E_NOT_RUNNING (-6)
#define KEEL_WEBVIEW_E_TIMEOUT (-7)

typedef void (*keel_webview_message_fn)(const char* text, void* user_data);

typedef struct keel_webview_config {
    const char* data_dir;
    const char* title;
    int32_t width;
    int32_t height;
    int32_t min_width;
    int32_t min_height;
    int32_t enable_devtools;
    int32_t reserved;
    keel_webview_message_fn on_message;
    void* on_message_user;
} keel_webview_config;

/*
 * 内存资源表：页面 / 壳的相对路径（如 "shell/index.html"、"ui/template-ui/index.html"）
 * 直接映射为字节，由 WebResourceRequested 回调创建内存 IStream 返回，不落盘。
 * 必须在 keel_webview_start 之前调用（启动后资源表只读）。
 */
KEEL_WEBVIEW_API int32_t keel_webview_clear_resources(void);
KEEL_WEBVIEW_API int32_t keel_webview_add_resource(const char* path, const uint8_t* data, int32_t size);

KEEL_WEBVIEW_API int32_t keel_webview_start(const keel_webview_config* config);
KEEL_WEBVIEW_API int32_t keel_webview_stop(void);
KEEL_WEBVIEW_API int32_t keel_webview_is_running(void);
KEEL_WEBVIEW_API int32_t keel_webview_show(void);
KEEL_WEBVIEW_API int32_t keel_webview_send(const char* text);
KEEL_WEBVIEW_API const char* keel_webview_last_error(void);

#ifdef __cplusplus
}
#endif

#endif /* KEEL_WEBVIEW_H */
