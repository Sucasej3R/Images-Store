# TG WebProxy NoSafeBrowsing (LSPosed Module)

极简无界面 LSPosed 模块，专用于消除 Telegram 官方及第三方安卓客户端在大陆/无 GMS 环境下使用 WEB 代理时，因 `WebProxyTransport` 硬编码 `setSafeBrowsingEnabled(true)` 触发 Chromium `WillProcessResponse` 挂起 5~7.5 秒的问题。

## 工作原理（四层保险）

1. **Manifest MetaData 拦截**：Hook `ApplicationPackageManager.getApplicationInfo`，向目标 TG 客户端注入 `android.webkit.WebView.EnableSafeBrowsing = false`，防止 WebView 初始化时提前唤醒 GMS。
2. **`startSafeBrowsing` 短路**：拦截 `WebView.startSafeBrowsing(Context, ValueCallback)` 直接回调 `false`。
3. **具体 `WebSettings` 实现类 Hook**：通过 `WebView.getSettings()` 拿到运行时真实实现类（避开抽象类 `WebSettings` 无法直接 Hook 的坑），强制将 `setSafeBrowsingEnabled(true)` 改写为 `false`。
4. **`loadUrl` 兜底**：在 `WebView.loadUrl` 访问 `?bridge=` 前再次确保 `SafeBrowsing = false`（日志不打印任何 URL/密钥/nonce）。

## 编译 APK

- **方式 A（零环境，GitHub Actions 一键云编译）**：把本目录推到任意 GitHub 仓库（公开/私有均可），进入 **Actions → Build LSPosed Module APK → Run workflow**，约 1 分钟即可在 Artifacts 下载已签名可直接安装的 `app-release.apk`。
- **方式 B（本地编译）**：在装有 JDK 17 + Android SDK (API 35) + Gradle 8.11 的电脑执行 `gradle assembleRelease`（产物位于 `app/build/outputs/apk/release/`）。

## 使用方法

1. 安装编译好的 APK（无桌面图标，属正常现象）。
2. 打开 **LSPosed Manager → 模块 → TG WebProxy NoSafeBrowsing**，启用模块，在作用域中勾选你使用的 Telegram / 第三方客户端（已预置官方、Nekogram、NekoX、Cherrygram、exteraGram、AyuGram、OctoGram、Forkgram 等推荐包名，也可手动勾选其他包名）。
3. 强行停止并重新打开 Telegram，即可在 **LSPosed → 日志** 看到 `[TGProxyNoSB] active in ...` 与 `enforced SafeBrowsing=false on bridge load in ...`。
