/*
 * 通用 WebView2 外壳实现。
 *
 * 线程模型：
 *   - 插件线程调用 keel_webview_start，等待窗口/WebView2 初始化完成；
 *   - UI 线程拥有窗口、WebView2 与消息循环；
 *   - 页面发来的每条 web message 原样经 on_message 回调给 Kotlin 插件；
 *   - Kotlin 插件通过 keel_webview_send 投递原始字符串，C++ 侧仅在 UI 线程
 *     调用 PostWebMessageAsString，不做任何业务解析。
 */

#include "keel_webview.h"

#include <windows.h>
#include <dwmapi.h>
#include <shlobj.h>
#include <shellapi.h>
#include <shlwapi.h>
#include <wrl/client.h>
#include <wrl/event.h>
#include <wrl/implements.h>

#include <WebView2.h>

#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <cwchar>
#include <future>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {

using Microsoft::WRL::Callback;
using Microsoft::WRL::ComPtr;

constexpr UINT kWmSendText = WM_APP + 11;
constexpr UINT kWmShowWindow = WM_APP + 12;
constexpr UINT kWmStopAndDestroy = WM_APP + 13;
constexpr const wchar_t* kWindowClass = L"KeelWebViewWindow";
constexpr const wchar_t* kBaseUrl = L"https://keel.local";
constexpr const wchar_t* kStartUrl = L"https://keel.local/shell/index.html";
constexpr DWORD kDwmwaUseImmersiveDarkMode = 20;
constexpr DWORD kDwmwaUseImmersiveDarkModeLegacy = 19;

HINSTANCE ModuleHandle() {
    static HINSTANCE instance = [] {
        HMODULE module = nullptr;
        GetModuleHandleExW(
            GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
            reinterpret_cast<LPCWSTR>(&ModuleHandle),
            &module);
        return reinterpret_cast<HINSTANCE>(module);
    }();
    return instance;
}

bool LogEnabled() {
    static bool enabled = [] {
        char buffer[8] = {};
        DWORD length = GetEnvironmentVariableA("KEEL_WEBVIEW_LOG", buffer, sizeof(buffer));
        return length > 0 && buffer[0] != '0';
    }();
    return enabled;
}

void Log(const char* format, ...) {
    if (!LogEnabled()) return;
    char buffer[4096];
    va_list args;
    va_start(args, format);
    vsnprintf(buffer, sizeof(buffer), format, args);
    va_end(args);
    printf("%s\n", buffer);
    fflush(stdout);
    OutputDebugStringA(buffer);
    OutputDebugStringA("\n");
}

std::mutex g_error_lock;
std::string g_last_error;

// 页面资源常驻内存，虚拟主机直接返回内存流；不把明文 JS / wasm 释放到用户磁盘。
std::mutex g_resource_lock;
std::unordered_map<std::string, std::vector<uint8_t>> g_resources;

void SetError(const std::string& text) {
    std::lock_guard<std::mutex> lock(g_error_lock);
    g_last_error = text;
    if (!text.empty()) Log("[keel-webview] error: %s", text.c_str());
}

std::string LastErrorText() {
    std::lock_guard<std::mutex> lock(g_error_lock);
    return g_last_error;
}

std::wstring Utf8ToWide(const char* text) {
    if (text == nullptr || *text == '\0') return std::wstring();
    int length = MultiByteToWideChar(CP_UTF8, 0, text, -1, nullptr, 0);
    if (length <= 1) return std::wstring();
    std::wstring result(static_cast<size_t>(length - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, text, -1, result.data(), length);
    return result;
}

std::string WideToUtf8(const std::wstring& text) {
    if (text.empty()) return std::string();
    int length = WideCharToMultiByte(CP_UTF8, 0, text.c_str(), -1, nullptr, 0, nullptr, nullptr);
    if (length <= 1) return std::string();
    std::string result(static_cast<size_t>(length - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, text.c_str(), -1, result.data(), length, nullptr, nullptr);
    return result;
}

std::wstring JoinPath(const std::wstring& directory, const std::wstring& relative) {
    if (directory.empty()) return relative;
    wchar_t last = directory.back();
    if (last == L'\\' || last == L'/') return directory + relative;
    return directory + L"\\" + relative;
}

std::wstring AbsolutePath(const std::wstring& path) {
    DWORD required = GetFullPathNameW(path.c_str(), 0, nullptr, nullptr);
    if (required == 0) return path;
    std::wstring buffer(required, L'\0');
    DWORD written = GetFullPathNameW(path.c_str(), required, buffer.data(), nullptr);
    if (written == 0 || written >= required) return path;
    buffer.resize(written);
    return buffer;
}

struct UiContext {
    std::wstring data_dir;
    std::wstring title = L"Keel UI";
    int width = 1120;
    int height = 760;
    int min_width = 860;
    int min_height = 600;
    bool devtools = false;
    keel_webview_message_fn on_message = nullptr;
    void* on_message_user = nullptr;

    std::promise<int32_t> init;
    std::atomic<bool> init_done{false};

    ComPtr<ICoreWebView2Environment> environment;
    ComPtr<ICoreWebView2Controller> controller;
    ComPtr<ICoreWebView2> webview;
};

std::atomic<bool> g_running{false};
std::atomic<HWND> g_hwnd{nullptr};
std::mutex g_thread_lock;
std::thread g_thread;
UiContext* g_ui = nullptr;

void FinishInit(UiContext* context, int32_t code) {
    if (context == nullptr || context->init_done.exchange(true)) return;
    try {
        context->init.set_value(code);
    } catch (...) {
    }
}

// ---------------------------------------------------------------------------
// 资源服务
// ---------------------------------------------------------------------------

std::wstring UrlPathToRelative(const std::wstring& uri) {
    const std::wstring prefix = kBaseUrl;
    if (uri.compare(0, prefix.size(), prefix) != 0) return std::wstring();
    std::wstring path = uri.substr(prefix.size());
    size_t query = path.find_first_of(L"?#");
    if (query != std::wstring::npos) path = path.substr(0, query);
    if (path.empty() || path == L"/") return L"shell\\index.html";
    if (path.front() == L'/') path.erase(path.begin());

    std::wstring decoded;
    decoded.reserve(path.size());
    for (size_t i = 0; i < path.size(); ++i) {
        if (path[i] == L'%' && i + 2 < path.size()) {
            auto hex = [](wchar_t c) -> int {
                if (c >= L'0' && c <= L'9') return c - L'0';
                if (c >= L'a' && c <= L'f') return c - L'a' + 10;
                if (c >= L'A' && c <= L'F') return c - L'A' + 10;
                return -1;
            };
            int high = hex(path[i + 1]);
            int low = hex(path[i + 2]);
            if (high >= 0 && low >= 0) {
                decoded.push_back(static_cast<wchar_t>(high * 16 + low));
                i += 2;
                continue;
            }
        }
        decoded.push_back(path[i]);
    }

    std::wstring lowered = decoded;
    for (wchar_t& c : lowered) {
        if (c == L'/') c = L'\\';
    }
    if (lowered.find(L"..") != std::wstring::npos) return std::wstring();
    return lowered;
}

const wchar_t* ContentTypeFor(const std::wstring& path) {
    auto ends_with = [&path](const wchar_t* suffix) {
        size_t length = wcslen(suffix);
        return path.size() >= length &&
               _wcsicmp(path.c_str() + path.size() - length, suffix) == 0;
    };
    if (ends_with(L".html")) return L"text/html; charset=utf-8";
    if (ends_with(L".js") || ends_with(L".mjs")) return L"text/javascript; charset=utf-8";
    if (ends_with(L".wasm")) return L"application/wasm";
    if (ends_with(L".css")) return L"text/css; charset=utf-8";
    if (ends_with(L".json")) return L"application/json; charset=utf-8";
    if (ends_with(L".ttf")) return L"font/ttf";
    if (ends_with(L".ttc")) return L"font/collection";
    if (ends_with(L".otf")) return L"font/otf";
    if (ends_with(L".svg")) return L"image/svg+xml";
    if (ends_with(L".png")) return L"image/png";
    if (ends_with(L".ico")) return L"image/x-icon";
    if (ends_with(L".woff2")) return L"font/woff2";
    return L"application/octet-stream";
}

std::wstring ResponseHeadersFor(const std::wstring& path) {
    std::wstring headers = L"Content-Type: ";
    headers += ContentTypeFor(path);
    headers +=
        L"\r\nCache-Control: no-store"
        L"\r\nCross-Origin-Opener-Policy: same-origin"
        L"\r\nCross-Origin-Embedder-Policy: require-corp";
    return headers;
}

std::wstring SystemFontsDir() {
    static std::wstring cached = [] {
        wchar_t buffer[MAX_PATH] = {};
        UINT length = GetWindowsDirectoryW(buffer, MAX_PATH);
        return length > 0 ? JoinPath(std::wstring(buffer, length), L"Fonts")
                          : std::wstring(L"C:\\Windows\\Fonts");
    }();
    return cached;
}

/** 优先现代中文字体；等线是单面 TTF，比微软雅黑的 TTC 更省心。 */
std::wstring FindSystemFont() {
    static std::wstring cached = [] {
        std::wstring directory = SystemFontsDir();
        const wchar_t* candidates[] = {L"Deng.ttf", L"msyh.ttc", L"simhei.ttf", L"simsun.ttc"};
        for (const wchar_t* name : candidates) {
            std::wstring path = JoinPath(directory, name);
            DWORD attributes = GetFileAttributesW(path.c_str());
            if (attributes != INVALID_FILE_ATTRIBUTES &&
                (attributes & FILE_ATTRIBUTE_DIRECTORY) == 0) {
                Log("[keel-webview] 系统字体：%s", WideToUtf8(path).c_str());
                return path;
            }
        }
        return std::wstring();
    }();
    return cached;
}

ComPtr<IStream> BytesStream(const void* data, size_t size) {
    ComPtr<IStream> stream;
    HGLOBAL memory = GlobalAlloc(GMEM_MOVEABLE, size == 0 ? 1 : size);
    if (memory == nullptr) return stream;
    void* target = GlobalLock(memory);
    if (target != nullptr) {
        if (size > 0 && data != nullptr) memcpy(target, data, size);
        GlobalUnlock(memory);
    }
    CreateStreamOnHGlobal(memory, TRUE, stream.ReleaseAndGetAddressOf());
    return stream;
}

ComPtr<IStream> MemoryStream(const std::string& text) {
    return BytesStream(text.data(), text.size());
}

void ServeResource(UiContext* context, ICoreWebView2WebResourceRequestedEventArgs* args) {
    ComPtr<ICoreWebView2WebResourceRequest> request;
    args->get_Request(&request);
    LPWSTR raw_uri = nullptr;
    request->get_Uri(&raw_uri);
    std::wstring uri = raw_uri != nullptr ? raw_uri : L"";
    CoTaskMemFree(raw_uri);

    std::wstring relative = UrlPathToRelative(uri);
    if (relative.empty()) {
        ComPtr<IStream> stream = MemoryStream("forbidden");
        ComPtr<ICoreWebView2WebResourceResponse> response;
        context->environment->CreateWebResourceResponse(
            stream.Get(), 403, L"Forbidden", L"Content-Type: text/plain; charset=utf-8",
            response.ReleaseAndGetAddressOf());
        args->put_Response(response.Get());
        return;
    }

    // Compose wasm 没有系统字体管理器，中文会渲染成豆腐块；把系统字体当普通静态资源发给
    // 页面，由 UI 侧 fetch 后通过 Font(identity, data) 载入。
    if (relative == L"system-font") {
        std::wstring font_path = uri.find(L"font=simsun") != std::wstring::npos
                                     ? JoinPath(SystemFontsDir(), L"simsun.ttc")
                                     : FindSystemFont();
        ComPtr<IStream> font_stream;
        if (font_path.empty() ||
            FAILED(SHCreateStreamOnFileEx(
                font_path.c_str(), STGM_READ | STGM_SHARE_DENY_WRITE, FILE_ATTRIBUTE_NORMAL,
                FALSE, nullptr, font_stream.ReleaseAndGetAddressOf()))) {
            Log("[keel-webview] 系统字体不可用");
            ComPtr<IStream> stream = MemoryStream("font not found");
            ComPtr<ICoreWebView2WebResourceResponse> response;
            context->environment->CreateWebResourceResponse(
                stream.Get(), 404, L"Not Found", L"Content-Type: text/plain; charset=utf-8",
                response.ReleaseAndGetAddressOf());
            args->put_Response(response.Get());
            return;
        }
        ComPtr<ICoreWebView2WebResourceResponse> response;
        context->environment->CreateWebResourceResponse(
            font_stream.Get(), 200, L"OK", ResponseHeadersFor(font_path).c_str(),
            response.ReleaseAndGetAddressOf());
        args->put_Response(response.Get());
        return;
    }

    if (relative == L"favicon.ico") {
        ComPtr<IStream> stream = BytesStream(nullptr, 0);
        ComPtr<ICoreWebView2WebResourceResponse> response;
        context->environment->CreateWebResourceResponse(
            stream.Get(), 204, L"No Content", L"", response.ReleaseAndGetAddressOf());
        args->put_Response(response.Get());
        return;
    }

    std::string key = WideToUtf8(relative);
    for (char& c : key) {
        if (c == '\\') c = '/';
    }
    std::vector<uint8_t> bytes;
    bool found = false;
    {
        std::lock_guard<std::mutex> lock(g_resource_lock);
        auto it = g_resources.find(key);
        if (it != g_resources.end()) {
            bytes = it->second;
            found = true;
        }
    }
    if (!found) {
        Log("[keel-webview] 404 %s", key.c_str());
        ComPtr<IStream> stream = MemoryStream("not found");
        ComPtr<ICoreWebView2WebResourceResponse> response;
        context->environment->CreateWebResourceResponse(
            stream.Get(), 404, L"Not Found", L"Content-Type: text/plain; charset=utf-8",
            response.ReleaseAndGetAddressOf());
        args->put_Response(response.Get());
        return;
    }

    ComPtr<IStream> stream = BytesStream(bytes.data(), bytes.size());
    ComPtr<ICoreWebView2WebResourceResponse> response;
    context->environment->CreateWebResourceResponse(
        stream.Get(), 200, L"OK", ResponseHeadersFor(relative).c_str(),
        response.ReleaseAndGetAddressOf());
    args->put_Response(response.Get());
}

// ---------------------------------------------------------------------------
// 窗口与 WebView2
// ---------------------------------------------------------------------------

void ResizeWebView(UiContext* context, HWND hwnd) {
    if (context == nullptr || context->controller == nullptr) return;
    RECT bounds;
    GetClientRect(hwnd, &bounds);
    UINT dpi = GetDpiForWindow(hwnd);
    if (dpi > 0) {
        ComPtr<ICoreWebView2Controller3> controller3;
        if (SUCCEEDED(context->controller.As(&controller3)) && controller3 != nullptr) {
            controller3->put_RasterizationScale(static_cast<double>(dpi) / 96.0);
        }
    }
    context->controller->put_Bounds(bounds);
}

void ConfigureWebView(UiContext* context) {
    ComPtr<ICoreWebView2Settings> settings;
    if (SUCCEEDED(context->webview->get_Settings(settings.ReleaseAndGetAddressOf())) &&
        settings != nullptr) {
        settings->put_AreDevToolsEnabled(context->devtools ? TRUE : FALSE);
        settings->put_AreDefaultContextMenusEnabled(context->devtools ? TRUE : FALSE);
        settings->put_IsStatusBarEnabled(FALSE);
        settings->put_IsZoomControlEnabled(FALSE);
    }

    ResizeWebView(context, g_hwnd.load());
    context->controller->put_IsVisible(TRUE);

    context->webview->AddWebResourceRequestedFilter(
        L"https://keel.local/*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL);
    EventRegistrationToken resource_token{};
    context->webview->add_WebResourceRequested(
        Callback<ICoreWebView2WebResourceRequestedEventHandler>(
            [context](ICoreWebView2*, ICoreWebView2WebResourceRequestedEventArgs* args) -> HRESULT {
                ServeResource(context, args);
                return S_OK;
            })
            .Get(),
        &resource_token);

    EventRegistrationToken message_token{};
    context->webview->add_WebMessageReceived(
        Callback<ICoreWebView2WebMessageReceivedEventHandler>(
            [](ICoreWebView2*, ICoreWebView2WebMessageReceivedEventArgs* args) -> HRESULT {
                LPWSTR raw = nullptr;
                std::string text;
                if (SUCCEEDED(args->TryGetWebMessageAsString(&raw)) && raw != nullptr) {
                    text = WideToUtf8(raw);
                    CoTaskMemFree(raw);
                } else {
                    raw = nullptr;
                    if (SUCCEEDED(args->get_WebMessageAsJson(&raw)) && raw != nullptr) {
                        text = WideToUtf8(raw);
                        CoTaskMemFree(raw);
                    }
                }
                if (text.empty() || g_ui == nullptr) return S_OK;
                Log("[keel-webview] <- %s", text.c_str());
                if (g_ui->on_message != nullptr) {
                    g_ui->on_message(text.c_str(), g_ui->on_message_user);
                }
                return S_OK;
            })
            .Get(),
        &message_token);

    EventRegistrationToken navigation_token{};
    context->webview->add_NavigationStarting(
        Callback<ICoreWebView2NavigationStartingEventHandler>(
            [](ICoreWebView2*, ICoreWebView2NavigationStartingEventArgs* args) -> HRESULT {
                LPWSTR raw = nullptr;
                args->get_Uri(&raw);
                std::wstring uri = raw != nullptr ? raw : L"";
                CoTaskMemFree(raw);
                const std::wstring prefix = L"https://keel.local/";
                if (uri != L"about:blank" && uri.compare(0, prefix.size(), prefix) != 0) {
                    Log("[keel-webview] 拦截外部导航：%s", WideToUtf8(uri).c_str());
                    args->put_Cancel(TRUE);
                }
                return S_OK;
            })
            .Get(),
        &navigation_token);

    context->webview->Navigate(kStartUrl);
}

void CreateWebView(UiContext* context) {
    const std::wstring profile_dir = JoinPath(context->data_dir, L"WebView2");
    SHCreateDirectoryExW(nullptr, profile_dir.c_str(), nullptr);
    HRESULT hr = CreateCoreWebView2EnvironmentWithOptions(
        nullptr, profile_dir.c_str(), nullptr,
        Callback<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>(
            [context](HRESULT result, ICoreWebView2Environment* environment) -> HRESULT {
                if (FAILED(result) || environment == nullptr) {
                    SetError("WebView2 Runtime 初始化失败（HRESULT=" +
                             std::to_string(static_cast<long>(result)) +
                             "），请安装 Microsoft Edge WebView2 Runtime");
                    FinishInit(context, KEEL_WEBVIEW_E_RUNTIME);
                    return S_OK;
                }
                context->environment = environment;

                HRESULT controller_result = environment->CreateCoreWebView2Controller(
                    g_hwnd.load(),
                    Callback<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>(
                        [context](HRESULT create_result,
                                  ICoreWebView2Controller* controller) -> HRESULT {
                            if (FAILED(create_result) || controller == nullptr) {
                                SetError("WebView2 控制器创建失败（HRESULT=" +
                                         std::to_string(static_cast<long>(create_result)) + "）");
                                FinishInit(context, KEEL_WEBVIEW_E_INIT);
                                return S_OK;
                            }
                            context->controller = controller;
                            controller->get_CoreWebView2(context->webview.ReleaseAndGetAddressOf());
                            ConfigureWebView(context);

                            HWND hwnd = g_hwnd.load();
                            if (hwnd != nullptr) {
                                ShowWindow(hwnd, SW_SHOW);
                                UpdateWindow(hwnd);
                            }
                            Log("[keel-webview] ready");
                            FinishInit(context, KEEL_WEBVIEW_OK);
                            return S_OK;
                        })
                        .Get());
                if (FAILED(controller_result)) {
                    SetError("WebView2 控制器请求失败（HRESULT=" +
                             std::to_string(static_cast<long>(controller_result)) + "）");
                    FinishInit(context, KEEL_WEBVIEW_E_INIT);
                }
                return S_OK;
            })
            .Get());
    if (FAILED(hr)) {
        SetError("WebView2 环境创建失败（HRESULT=" + std::to_string(static_cast<long>(hr)) +
                 "），请安装 Microsoft Edge WebView2 Runtime");
        FinishInit(context, KEEL_WEBVIEW_E_RUNTIME);
    }
}

LRESULT CALLBACK WindowProc(HWND hwnd, UINT message, WPARAM wparam, LPARAM lparam) {
    switch (message) {
        case WM_SIZE:
            ResizeWebView(g_ui, hwnd);
            return 0;
        case WM_DPICHANGED: {
            auto* suggested = reinterpret_cast<RECT*>(lparam);
            if (suggested != nullptr) {
                SetWindowPos(hwnd, nullptr, suggested->left, suggested->top,
                             suggested->right - suggested->left,
                             suggested->bottom - suggested->top,
                             SWP_NOZORDER | SWP_NOACTIVATE);
            }
            ResizeWebView(g_ui, hwnd);
            return 0;
        }
        case WM_GETMINMAXINFO: {
            auto* info = reinterpret_cast<MINMAXINFO*>(lparam);
            if (g_ui != nullptr) {
                info->ptMinTrackSize.x = g_ui->min_width;
                info->ptMinTrackSize.y = g_ui->min_height;
            }
            return 0;
        }
        case WM_CLOSE:
            DestroyWindow(hwnd);
            return 0;
        case kWmShowWindow:
            ShowWindow(hwnd, SW_SHOW);
            SetForegroundWindow(hwnd);
            return 0;
        case kWmStopAndDestroy:
            DestroyWindow(hwnd);
            return 0;
        case kWmSendText: {
            std::unique_ptr<std::string> text(reinterpret_cast<std::string*>(lparam));
            if (g_ui != nullptr && g_ui->webview != nullptr && text != nullptr && !text->empty()) {
                Log("[keel-webview] -> %s", text->c_str());
                std::wstring wide = Utf8ToWide(text->c_str());
                g_ui->webview->PostWebMessageAsString(wide.c_str());
            }
            return 0;
        }
        case WM_DESTROY:
            PostQuitMessage(0);
            return 0;
        default:
            break;
    }
    return DefWindowProcW(hwnd, message, wparam, lparam);
}

bool RegisterWindowClass() {
    static std::once_flag once;
    static bool registered = false;
    std::call_once(once, [] {
        WNDCLASSEXW window_class{};
        window_class.cbSize = sizeof(window_class);
        window_class.style = CS_HREDRAW | CS_VREDRAW;
        window_class.lpfnWndProc = WindowProc;
        window_class.hInstance = ModuleHandle();
        window_class.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        window_class.hbrBackground = static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH));
        window_class.lpszClassName = kWindowClass;
        registered = RegisterClassExW(&window_class) != 0;
        if (!registered && GetLastError() == ERROR_CLASS_ALREADY_EXISTS) registered = true;
    });
    return registered;
}

void UiThreadMain(UiContext* context) {
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);

    UINT dpi = GetDpiForSystem();
    double dpi_scale = dpi > 0 ? static_cast<double>(dpi) / 96.0 : 1.0;
    auto scale_size = [dpi_scale](int value) {
        return static_cast<int>(value * dpi_scale + 0.5);
    };
    context->width = scale_size(context->width);
    context->height = scale_size(context->height);
    context->min_width = scale_size(context->min_width);
    context->min_height = scale_size(context->min_height);

    if (!RegisterWindowClass()) {
        SetError("注册窗口类失败（GetLastError=" + std::to_string(GetLastError()) + "）");
        FinishInit(context, KEEL_WEBVIEW_E_WINDOW);
        delete context;
        CoUninitialize();
        g_running.store(false);
        return;
    }

    RECT work{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
    int width = context->width > 0 ? context->width : 1120;
    int height = context->height > 0 ? context->height : 760;
    int x = work.left + ((work.right - work.left) - width) / 2;
    int y = work.top + ((work.bottom - work.top) - height) / 2;

    HWND hwnd = CreateWindowExW(0, kWindowClass, context->title.c_str(), WS_OVERLAPPEDWINDOW, x, y,
                                width, height, nullptr, nullptr, ModuleHandle(), nullptr);
    if (hwnd == nullptr) {
        SetError("创建窗口失败（GetLastError=" + std::to_string(GetLastError()) + "）");
        FinishInit(context, KEEL_WEBVIEW_E_WINDOW);
        delete context;
        CoUninitialize();
        g_running.store(false);
        return;
    }

    SendMessageW(hwnd, WM_SETICON, ICON_BIG, reinterpret_cast<LPARAM>(LoadIconW(nullptr, IDI_APPLICATION)));
    SendMessageW(hwnd, WM_SETICON, ICON_SMALL, reinterpret_cast<LPARAM>(LoadIconW(nullptr, IDI_APPLICATION)));
    BOOL dark = TRUE;
    if (FAILED(DwmSetWindowAttribute(hwnd, kDwmwaUseImmersiveDarkMode, &dark, sizeof(dark)))) {
        DwmSetWindowAttribute(hwnd, kDwmwaUseImmersiveDarkModeLegacy, &dark, sizeof(dark));
    }

    g_hwnd.store(hwnd);
    g_ui = context;
    CreateWebView(context);

    MSG message;
    while (GetMessageW(&message, nullptr, 0, 0) > 0) {
        TranslateMessage(&message);
        DispatchMessageW(&message);
    }

    UnregisterClassW(kWindowClass, ModuleHandle());
    g_hwnd.store(nullptr);
    g_ui = nullptr;
    delete context;
    CoUninitialize();
    g_running.store(false);
}

}  // namespace

extern "C" {

int32_t keel_webview_clear_resources(void) {
    std::lock_guard<std::mutex> lock(g_resource_lock);
    g_resources.clear();
    return KEEL_WEBVIEW_OK;
}

int32_t keel_webview_add_resource(const char* path, const uint8_t* data, int32_t size) {
    if (path == nullptr || size < 0 || (size > 0 && data == nullptr)) {
        return KEEL_WEBVIEW_E_INVALID_ARG;
    }
    std::string key(path);
    for (char& c : key) {
        if (c == '\\') c = '/';
    }
    while (!key.empty() && key.front() == '/') key.erase(key.begin());
    if (key.empty() || key.find("..") != std::string::npos) {
        return KEEL_WEBVIEW_E_INVALID_ARG;
    }
    std::vector<uint8_t> bytes;
    if (size > 0) {
        auto* begin = static_cast<const uint8_t*>(data);
        bytes.assign(begin, begin + size);
    }
    {
        std::lock_guard<std::mutex> lock(g_resource_lock);
        g_resources[key] = std::move(bytes);
    }
    return KEEL_WEBVIEW_OK;
}

int32_t keel_webview_start(const keel_webview_config* config) {
    if (config == nullptr || config->data_dir == nullptr) {
        SetError("参数无效：data_dir 不能为空");
        return KEEL_WEBVIEW_E_INVALID_ARG;
    }

    std::lock_guard<std::mutex> lock(g_thread_lock);
    if (g_running.load()) return KEEL_WEBVIEW_E_ALREADY_RUNNING;
    if (g_thread.joinable()) g_thread.join();
    SetError("");

    if (!SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2)) {
        Log("[keel-webview] 进程 DPI 感知设置失败：%lu", GetLastError());
    }

    auto* context = new UiContext();
    context->data_dir = AbsolutePath(Utf8ToWide(config->data_dir));
    if (config->title != nullptr && *config->title != '\0') {
        context->title = Utf8ToWide(config->title);
    }
    context->width = config->width > 0 ? config->width : 1120;
    context->height = config->height > 0 ? config->height : 760;
    context->min_width = config->min_width > 0 ? config->min_width : 860;
    context->min_height = config->min_height > 0 ? config->min_height : 600;
    context->devtools = config->enable_devtools != 0;
    context->on_message = config->on_message;
    context->on_message_user = config->on_message_user;

    std::future<int32_t> init_result = context->init.get_future();
    g_running.store(true);
    g_thread = std::thread(UiThreadMain, context);

    int32_t result = KEEL_WEBVIEW_E_TIMEOUT;
    if (init_result.wait_for(std::chrono::seconds(5)) == std::future_status::ready) {
        result = init_result.get();
    } else {
        Log("[keel-webview] 初始化仍在进行，先返回成功");
        result = KEEL_WEBVIEW_OK;
    }

    if (result != KEEL_WEBVIEW_OK) {
        HWND hwnd = g_hwnd.load();
        if (hwnd != nullptr) PostMessageW(hwnd, kWmStopAndDestroy, 0, 0);
        if (g_thread.joinable()) g_thread.join();
        g_running.store(false);
        return result;
    }

    Log("[keel-webview] started");
    return KEEL_WEBVIEW_OK;
}

int32_t keel_webview_stop(void) {
    std::lock_guard<std::mutex> lock(g_thread_lock);
    if (!g_running.load() && !g_thread.joinable()) return KEEL_WEBVIEW_E_NOT_RUNNING;
    HWND hwnd = g_hwnd.load();
    if (hwnd != nullptr) PostMessageW(hwnd, kWmStopAndDestroy, 0, 0);
    if (g_thread.joinable()) g_thread.join();
    g_running.store(false);
    Log("[keel-webview] stopped");
    return KEEL_WEBVIEW_OK;
}

int32_t keel_webview_is_running(void) {
    return g_running.load() ? 1 : 0;
}

int32_t keel_webview_show(void) {
    HWND hwnd = g_hwnd.load();
    if (hwnd == nullptr) return KEEL_WEBVIEW_E_NOT_RUNNING;
    PostMessageW(hwnd, kWmShowWindow, 0, 0);
    return KEEL_WEBVIEW_OK;
}

int32_t keel_webview_send(const char* text) {
    if (text == nullptr) return KEEL_WEBVIEW_E_INVALID_ARG;
    HWND hwnd = g_hwnd.load();
    if (hwnd == nullptr) return KEEL_WEBVIEW_E_NOT_RUNNING;
    auto* payload = new std::string(text);
    if (!PostMessageW(hwnd, kWmSendText, 0, reinterpret_cast<LPARAM>(payload))) {
        delete payload;
        return KEEL_WEBVIEW_E_NOT_RUNNING;
    }
    return KEEL_WEBVIEW_OK;
}

const char* keel_webview_last_error(void) {
    static thread_local std::string buffer;
    buffer = LastErrorText();
    return buffer.c_str();
}

}  // extern "C"
