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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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
    private static final AtomicLong LAST_BUDGET_LOG_MS = new AtomicLong(0L);
    private static final AtomicBoolean BUDGET_ERROR_LOGGED = new AtomicBoolean(false);
    private static final int TURRIT_BOOST_BUDGET_BYTES = 16 * 1024 * 1024;
    private static final int TURRIT_BOOST_MAX_REQUESTS_CAP = 256;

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
        hookTurritDownloadBudget(pkg, lpparam.classLoader);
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

    /**
     * Layer 6 (Turrit compatibility fix, update-resilient):
     * Turrit's FileLoadOperation.updateParams() honors MessagesController.downloadPremiumLevel (>1)
     * for 3x/real-speed mode (512 KiB chunks, 8 requests), but upstream-merged
     * FileLoadOperation.updateDownloadByteBudget() immediately overwrites downloadConnectionsCount=2
     * and byteBudget=2 MiB whenever UserConfig.isPremium() is false, capping cross-ocean throughput
     * at ~2 MB/s and making 3x identical to 1x.
     *
     * Update safety guarantees:
     * - Uses only unobfuscated upstream Telegram class/field/method names with *IfExists checks.
     * - Automatically skips on official Telegram (no downloadPremiumLevel field) or if a future
     *   Turrit release removes/renames updateDownloadByteBudget.
     * - Monotonic lift only (never lowers values), so if Turrit fixes this bug itself or the
     *   account is Premium, this hook naturally becomes a no-op.
     */
    private static void hookTurritDownloadBudget(final String pkg, ClassLoader classLoader) {
        try {
            Class<?> floCls = XposedHelpers.findClassIfExists(
                    "org.telegram.messenger.FileLoadOperation", classLoader);
            Class<?> mcCls = XposedHelpers.findClassIfExists(
                    "org.telegram.messenger.MessagesController", classLoader);
            if (floCls == null || mcCls == null) {
                return;
            }

            final Field premiumLevelField =
                    XposedHelpers.findFieldIfExists(mcCls, "downloadPremiumLevel");
            if (premiumLevelField == null) {
                return;
            }
            premiumLevelField.setAccessible(true);

            final Method mcGetInstance =
                    XposedHelpers.findMethodExactIfExists(mcCls, "getInstance", int.class);
            final Method updateBudgetMethod =
                    XposedHelpers.findMethodExactIfExists(floCls, "updateDownloadByteBudget");
            final Field useBudgetField =
                    XposedHelpers.findFieldIfExists(floCls, "useDownloadByteBudget");
            final Field accountField =
                    XposedHelpers.findFieldIfExists(floCls, "currentAccount");
            final Field chunkSizeField =
                    XposedHelpers.findFieldIfExists(floCls, "currentDownloadChunkSize");
            final Field connsField =
                    XposedHelpers.findFieldIfExists(floCls, "downloadConnectionsCount");
            final Field maxReqsField =
                    XposedHelpers.findFieldIfExists(floCls, "currentMaxDownloadRequests");

            if (mcGetInstance == null || updateBudgetMethod == null
                    || useBudgetField == null || accountField == null
                    || chunkSizeField == null || connsField == null || maxReqsField == null) {
                XposedBridge.log(TAG + " turrit download budget hook skipped in " + pkg
                        + " (layout changed)");
                return;
            }
            useBudgetField.setAccessible(true);
            accountField.setAccessible(true);
            chunkSizeField.setAccessible(true);
            connsField.setAccessible(true);
            maxReqsField.setAccessible(true);

            Field selectedAccTmp = null;
            try {
                Class<?> ucCls = XposedHelpers.findClassIfExists(
                        "org.telegram.messenger.UserConfig", classLoader);
                if (ucCls != null) {
                    selectedAccTmp = XposedHelpers.findFieldIfExists(ucCls, "selectedAccount");
                    if (selectedAccTmp != null) {
                        selectedAccTmp.setAccessible(true);
                    }
                }
            } catch (Throwable ignored) {
            }
            final Field selectedAccountField = selectedAccTmp;

            int nativeMaxConns = 8;
            try {
                Class<?> cmCls = XposedHelpers.findClassIfExists(
                        "org.telegram.tgnet.ConnectionsManager", classLoader);
                if (cmCls != null) {
                    Field f = XposedHelpers.findFieldIfExists(cmCls, "DownloadConnectionsCount");
                    if (f != null) {
                        f.setAccessible(true);
                        int v = f.getInt(null);
                        if (v >= 2 && v <= 16) {
                            nativeMaxConns = Math.min(v, 8);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            final int targetConnections = nativeMaxConns;

            XposedBridge.hookMethod(updateBudgetMethod, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object flo = param.thisObject;
                        if (flo == null || !useBudgetField.getBoolean(flo)) {
                            return;
                        }
                        int account = accountField.getInt(flo);
                        int level = readDownloadLevel(mcGetInstance, premiumLevelField, account);
                        if (level <= 1 && selectedAccountField != null) {
                            int sel = selectedAccountField.getInt(null);
                            if (sel != account) {
                                level = Math.max(level,
                                        readDownloadLevel(mcGetInstance, premiumLevelField, sel));
                            }
                        }
                        if (level <= 1) {
                            return;
                        }

                        int chunkSize = chunkSizeField.getInt(flo);
                        if (chunkSize <= 0) {
                            return;
                        }
                        int curConns = connsField.getInt(flo);
                        int curMaxReqs = maxReqsField.getInt(flo);
                        int targetMaxReqs = Math.min(
                                TURRIT_BOOST_MAX_REQUESTS_CAP,
                                Math.max(1, TURRIT_BOOST_BUDGET_BYTES / chunkSize));

                        boolean changed = false;
                        int newConns = curConns;
                        int newMaxReqs = curMaxReqs;
                        if (curConns < targetConnections) {
                            connsField.setInt(flo, targetConnections);
                            newConns = targetConnections;
                            changed = true;
                        }
                        if (curMaxReqs < targetMaxReqs) {
                            maxReqsField.setInt(flo, targetMaxReqs);
                            newMaxReqs = targetMaxReqs;
                            changed = true;
                        }
                        if (changed) {
                            long now = SystemClock.elapsedRealtime();
                            long prev = LAST_BUDGET_LOG_MS.get();
                            if (now - prev >= 3000L && LAST_BUDGET_LOG_MS.compareAndSet(prev, now)) {
                                XposedBridge.log(TAG + " turrit download budget lifted in " + pkg
                                        + " (level=" + level
                                        + ", chunk=" + (chunkSize / 1024) + "K"
                                        + ", conns=" + curConns + "->" + newConns
                                        + ", maxReq=" + curMaxReqs + "->" + newMaxReqs + ")");
                            }
                        }
                    } catch (Throwable t) {
                        if (BUDGET_ERROR_LOGGED.compareAndSet(false, true)) {
                            XposedBridge.log(TAG + " turrit download budget hook error: "
                                    + t.getMessage());
                        }
                    }
                }
            });
            XposedBridge.log(TAG + " hooked Turrit FileLoadOperation.updateDownloadByteBudget in "
                    + pkg + " (targetConns=" + targetConnections + ")");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " turrit download budget hook skipped: " + t.getMessage());
        }
    }

    private static int readDownloadLevel(Method mcGetInstance, Field premiumLevelField, int account) {
        try {
            Object mc = mcGetInstance.invoke(null, account);
            if (mc == null) {
                return 0;
            }
            return premiumLevelField.getInt(mc);
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
