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
#define KEEL_WEBVIEW_E_BUFFER_TOO_SMALL (-8)
#define KEEL_WEBVIEW_E_UNCHANGED (-9)

/* 镜像指针输入动作；x / y 为相对当前页面视口左上角的 0~1 归一化坐标 */
#define KEEL_WEBVIEW_POINTER_MOVE 0
#define KEEL_WEBVIEW_POINTER_DOWN 1
#define KEEL_WEBVIEW_POINTER_UP 2
#define KEEL_WEBVIEW_POINTER_WHEEL 3
#define KEEL_WEBVIEW_POINTER_LEAVE 4

/* 指针按钮位掩码，同时用于 down/up 的 button 参数与组合键状态 */
#define KEEL_WEBVIEW_BUTTON_LEFT 1
#define KEEL_WEBVIEW_BUTTON_RIGHT 2
#define KEEL_WEBVIEW_BUTTON_MIDDLE 4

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

/*
 * 画面镜像：把当前 WebView 页面按 fps 定时截图为 RGBA 8bit 帧（行距 width * 4，对应
 * DXGI_FORMAT_R8G8B8A8_UNORM），供同进程的 OpenVR / overlay 消费者把页面画进 VR。
 * 供同进程消费者直接经 GetModuleHandleW(L"keel_webview.dll") 解析导出使用。
 */
KEEL_WEBVIEW_API int32_t keel_webview_mirror_set_enabled(int32_t enabled, int32_t fps);

/*
 * 拉取最新一帧：
 *   - known_seq 与当前帧一致返回 KEEL_WEBVIEW_E_UNCHANGED；
 *   - 缓冲不足返回 KEEL_WEBVIEW_E_BUFFER_TOO_SMALL，并回填 width / height 供扩容重试；
 *   - 成功返回 KEEL_WEBVIEW_OK，像素复制到 dst（紧排 width * 4 字节行）；
 *   - 尚未产生帧或 WebView 未运行时返回 KEEL_WEBVIEW_E_NOT_RUNNING。
 */
KEEL_WEBVIEW_API int32_t keel_webview_mirror_copy_frame(uint64_t known_seq,
                                                        uint8_t* dst,
                                                        int32_t capacity,
                                                        int32_t* width,
                                                        int32_t* height,
                                                        uint64_t* seq);

/*
 * 向页面注入指针输入（内部经 DevTools Protocol 派发，不依赖桌面窗口焦点）；
 * wheel_delta 使用 CSS 像素单位，正数向下滚动。
 */
KEEL_WEBVIEW_API int32_t keel_webview_input_pointer(int32_t action,
                                                    float x,
                                                    float y,
                                                    int32_t button,
                                                    int32_t wheel_delta);

#ifdef __cplusplus
}
#endif

#endif /* KEEL_WEBVIEW_H */
