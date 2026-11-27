package dev.ayaka.tgwebproxy;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Bundle;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.util.Map;
import java.util.Set;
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
    private static final Set<String> HOOKED_PACKAGES = ConcurrentHashMap.newKeySet();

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
     * Layer 4: Final guard right before WebView.loadUrl navigates to a WEB proxy bridge URL.
     * Note: Never logs the bridge URL itself to avoid leaking capability/nonce.
     */
    private static void hookWebViewLoadUrl(final String pkg) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        XC_MethodHook loadHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof String)) {
                    return;
                }
                String url = (String) param.args[0];
                if (url.contains("?bridge=")) {
                    try {
                        WebView view = (WebView) param.thisObject;
                        view.getSettings().setSafeBrowsingEnabled(false);
                        XposedBridge.log(TAG + " enforced SafeBrowsing=false on bridge load in " + pkg);
                    } catch (Throwable ignored) {
                    }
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
}
