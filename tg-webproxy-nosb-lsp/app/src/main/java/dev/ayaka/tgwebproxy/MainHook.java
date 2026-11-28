package dev.ayaka.tgwebproxy;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed module that disables Android System WebView Google Safe Browsing checks
 * for scoped Telegram / 3rd-party Telegram clients.
 *
 * Prevents Chromium's BrowserURLLoaderThrottle::WillProcessResponse from holding
 * the WEB proxy bridge HTML response for ~5-7.5s waiting on unreachable Google
 * Safe Browsing endpoints in restricted networks.
 */
public final class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[TGProxyNoSB]";
    private static final String META_ENABLE_SAFE_BROWSING =
            "android.webkit.WebView.EnableSafeBrowsing";

    private static final Set<Class<?>> HOOKED_SETTINGS_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Set<Class<?>> HOOKED_CLIENT_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Set<Class<?>> OVERRIDDEN_PAGE_START_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Set<Class<?>> OVERRIDDEN_PAGE_FINISH_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Set<String> HOOKED_PACKAGES = ConcurrentHashMap.newKeySet();
    private static final Map<WebView, Long> BRIDGE_START_MS =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }
        if (lpparam.processName != null && lpparam.processName.contains("sandboxed_process")) {
            return;
        }
        final String pkg = lpparam.packageName;
        if (!HOOKED_PACKAGES.add(pkg)) {
            return;
        }

        XposedBridge.log(TAG + " active in " + pkg + " (proc=" + lpparam.processName + ")");

        hookManifestMetaData(pkg, lpparam.classLoader);
        hookStartSafeBrowsing(pkg);
        hookWebViewSettings();
        hookWebViewLoadUrl(pkg);
        hookWebViewClient(pkg);
    }

    /**
     * Layer 1: Inject android.webkit.WebView.EnableSafeBrowsing=false into ApplicationInfo.metaData
     * so Chromium's AwSafeBrowsingConfigHelper disables Safe Browsing at WebView startup
     * before GMS Safe Browsing is ever woken up.
     */
    private static void hookManifestMetaData(final String pkg, ClassLoader classLoader) {
        try {
            Class<?> pmCls = XposedHelpers.findClass(
                    "android.app.ApplicationPackageManager", classLoader);
            XposedBridge.hookAllMethods(pmCls, "getApplicationInfo", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 1 || !pkg.equals(param.args[0])) {
                        return;
                    }
                    Object res = param.getResult();
                    if (!(res instanceof ApplicationInfo)) {
                        return;
                    }
                    ApplicationInfo info = (ApplicationInfo) res;
                    Bundle meta = info.metaData == null
                            ? new Bundle()
                            : new Bundle(info.metaData);
                    meta.putBoolean(META_ENABLE_SAFE_BROWSING, false);
                    info.metaData = meta;
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + " manifest hook skipped: " + t.getMessage());
        }
    }

    /**
     * Layer 2: Short-circuit explicit WebView.startSafeBrowsing(Context, ValueCallback) calls.
     */
    private static void hookStartSafeBrowsing(final String pkg) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    WebView.class,
                    "startSafeBrowsing",
                    Context.class,
                    ValueCallback.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object cb = param.args[1];
                            if (cb instanceof ValueCallback) {
                                @SuppressWarnings("unchecked")
                                ValueCallback<Boolean> callback = (ValueCallback<Boolean>) cb;
                                callback.onReceiveValue(Boolean.FALSE);
                            }
                            param.setResult(null);
                            XposedBridge.log(TAG + " bypassed startSafeBrowsing in " + pkg);
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + " startSafeBrowsing hook skipped: " + t.getMessage());
        }
    }

    /**
     * Layer 3: Hook WebView.getSettings() to intercept concrete WebSettings subclass
     * (WebSettings.setSafeBrowsingEnabled is abstract and cannot be hooked directly)
     * and rewrite setSafeBrowsingEnabled(true) -> false.
     */
    private static void hookWebViewSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    WebView.class,
                    "getSettings",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object res = param.getResult();
                            if (!(res instanceof WebSettings)) {
                                return;
                            }
                            hookConcreteSettingsClass(res.getClass());
                            try {
                                ((WebSettings) res).setSafeBrowsingEnabled(false);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + " getSettings hook error: " + t.getMessage());
        }
    }

    private static void hookConcreteSettingsClass(Class<?> cls) {
        if (!HOOKED_SETTINGS_CLASSES.add(cls)) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    cls,
                    "setSafeBrowsingEnabled",
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(param.args[0])) {
                                param.args[0] = Boolean.FALSE;
                            }
                        }
                    }
            );
            XposedBridge.log(TAG + " hooked concrete WebSettings: " + cls.getName());
        } catch (Throwable t) {
            XposedBridge.log(TAG + " concrete WebSettings hook failed (" + cls.getName() + "): " + t.getMessage());
        }
    }

    /**
     * Layer 4 & Renderer Boost: Enforce SafeBrowsing=false, pin offscreen renderer to
     * RENDERER_PRIORITY_IMPORTANT (waivedWhenNotVisible=false), resume WebView timers, and record
     * start timestamp for zero-secret bridge timing telemetry.
     * Note: Never logs the bridge URL itself to avoid leaking capability/nonce.
     */
    private static void hookWebViewLoadUrl(final String pkg) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        XC_MethodHook loadHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length < 1
                        || !(param.args[0] instanceof String)
                        || !(param.thisObject instanceof WebView)) {
                    return;
                }
                String url = (String) param.args[0];
                if (!url.contains("?bridge=")) {
                    return;
                }
                WebView view = (WebView) param.thisObject;
                long now = SystemClock.elapsedRealtime();
                Long prev = BRIDGE_START_MS.get(view);
                if (prev != null && now - prev < 50L) {
                    return;
                }
                BRIDGE_START_MS.put(view, now);
                param.setObjectExtra("tg_bridge_t0", now);

                try {
                    view.getSettings().setSafeBrowsingEnabled(false);
                } catch (Throwable ignored) {
                }
                try {
                    view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
                } catch (Throwable ignored) {
                }
                try {
                    view.onResume();
                    view.resumeTimers();
                } catch (Throwable ignored) {
                }

                int prio = -1;
                boolean waived = true;
                try {
                    prio = view.getRendererRequestedPriority();
                    waived = view.getRendererPriorityWaivedWhenNotVisible();
                } catch (Throwable ignored) {
                }
                XposedBridge.log(TAG + " bridge loadUrl in " + pkg
                        + " (sb=false, prio=" + prio + ", waived=" + waived + ")");
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object t0Obj = param.getObjectExtra("tg_bridge_t0");
                if (t0Obj instanceof Long) {
                    long dt = SystemClock.elapsedRealtime() - (Long) t0Obj;
                    XposedBridge.log(TAG + " +" + dt + "ms loadUrl returned in " + pkg);
                }
            }
        };

        try {
            XposedHelpers.findAndHookMethod(WebView.class, "loadUrl", String.class, loadHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " loadUrl(String) hook error: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(WebView.class, "loadUrl", String.class, Map.class, loadHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " loadUrl(String,Map) hook error: " + t.getMessage());
        }
    }

    /**
     * Layer 5: Zero-secret client-side millisecond telemetry for bridge WebViews.
     */
    private static void hookWebViewClient(final String pkg) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    WebView.class,
                    "setWebViewClient",
                    WebViewClient.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length > 0
                                    && param.args[0] instanceof WebViewClient) {
                                hookConcreteClientClass(param.args[0].getClass(), pkg);
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + " setWebViewClient hook error: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(
                    WebViewClient.class,
                    "onPageStarted",
                    WebView.class,
                    String.class,
                    Bitmap.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.thisObject != null
                                    && OVERRIDDEN_PAGE_START_CLASSES.contains(param.thisObject.getClass())) {
                                return;
                            }
                            logBridgeEvent(param, "pageStarted");
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + " base onPageStarted hook error: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(
                    WebViewClient.class,
                    "onPageFinished",
                    WebView.class,
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.thisObject != null
                                    && OVERRIDDEN_PAGE_FINISH_CLASSES.contains(param.thisObject.getClass())) {
                                return;
                            }
                            logBridgeEvent(param, "pageFinished");
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + " base onPageFinished hook error: " + t.getMessage());
        }
    }

    private static void hookConcreteClientClass(final Class<?> cls, final String pkg) {
        if (!HOOKED_CLIENT_CLASSES.add(cls)) {
            return;
        }
        try {
            Method m = cls.getDeclaredMethod(
                    "shouldInterceptRequest", WebView.class, WebResourceRequest.class);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2
                            || !(param.args[0] instanceof WebView)) {
                        return;
                    }
                    Long t0 = BRIDGE_START_MS.get((WebView) param.args[0]);
                    if (t0 == null) {
                        return;
                    }
                    WebResourceRequest req = param.args[1] instanceof WebResourceRequest
                            ? (WebResourceRequest) param.args[1]
                            : null;
                    long dt = SystemClock.elapsedRealtime() - t0;
                    XposedBridge.log(TAG + " +" + dt + "ms req=" + classifyRequestKind(req));
                }
            });
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            XposedBridge.log(TAG + " shouldInterceptRequest hook failed (" + cls.getName()
                    + " in " + pkg + "): " + t.getMessage());
        }

        if (cls == WebViewClient.class) {
            return;
        }

        try {
            Method m = cls.getDeclaredMethod(
                    "onPageStarted", WebView.class, String.class, Bitmap.class);
            OVERRIDDEN_PAGE_START_CLASSES.add(cls);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    logBridgeEvent(param, "pageStarted");
                }
            });
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            XposedBridge.log(TAG + " onPageStarted hook failed (" + cls.getName() + "): "
                    + t.getMessage());
        }

        try {
            Method m = cls.getDeclaredMethod(
                    "onPageFinished", WebView.class, String.class);
            OVERRIDDEN_PAGE_FINISH_CLASSES.add(cls);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    logBridgeEvent(param, "pageFinished");
                }
            });
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            XposedBridge.log(TAG + " onPageFinished hook failed (" + cls.getName() + "): "
                    + t.getMessage());
        }

        try {
            Method m = cls.getDeclaredMethod(
                    "onRenderProcessGone", WebView.class, RenderProcessGoneDetail.class);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 1
                            || !(param.args[0] instanceof WebView)) {
                        return;
                    }
                    Long t0 = BRIDGE_START_MS.get((WebView) param.args[0]);
                    if (t0 == null) {
                        return;
                    }
                    boolean crashed = param.args.length > 1
                            && param.args[1] instanceof RenderProcessGoneDetail
                            && ((RenderProcessGoneDetail) param.args[1]).didCrash();
                    long dt = SystemClock.elapsedRealtime() - t0;
                    XposedBridge.log(TAG + " +" + dt + "ms renderProcessGone crashed=" + crashed);
                }
            });
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            XposedBridge.log(TAG + " onRenderProcessGone hook failed (" + cls.getName() + "): "
                    + t.getMessage());
        }
    }

    private static void logBridgeEvent(XC_MethodHook.MethodHookParam param, String event) {
        if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof WebView)) {
            return;
        }
        Long t0 = BRIDGE_START_MS.get((WebView) param.args[0]);
        if (t0 == null) {
            return;
        }
        long dt = SystemClock.elapsedRealtime() - t0;
        XposedBridge.log(TAG + " +" + dt + "ms " + event);
    }

    private static String classifyRequestKind(WebResourceRequest req) {
        if (req == null) {
            return "unknown";
        }
        Uri url = req.getUrl();
        if (url == null) {
            return "unknown";
        }
        String query = url.getEncodedQuery();
        if (query != null && (query.startsWith("bridge=") || query.contains("&bridge="))) {
            return "bridge";
        }
        String path = url.getPath();
        if (path != null) {
            if (path.endsWith("/api/v1/session")) {
                return "session";
            }
            if (path.endsWith("/api/v1/diag")) {
                return "diag";
            }
            if (path.endsWith("/api/v1/ws") || path.contains("/api/v1/ws/")) {
                return "ws";
            }
        }
        String scheme = url.getScheme();
        if ("ws".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme)) {
            return "ws";
        }
        return "other";
    }
}
