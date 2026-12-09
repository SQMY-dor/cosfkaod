package io.github.sqmy_dor.panoramicaod;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Bundle;
import android.provider.Settings;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * CosFkAod: let ColorOS use 全景沉浸 (panoramic AOD) while a third-party theme
 * is applied.
 *
 * 1) com.oplus.aod (息屏 17.001.0021): Y2.a.k(Context) returns true when the
 *    applied theme is a theme-store "global" theme (applyType 3) or the lock is
 *    taken over by a custom unlock package. That one check makes the AOD app
 *    refuse panoramic ("三方主题不支持全景息屏显示模式"), hide it in settings, and
 *    reset Setting_AodState to 0 on start (AodApplication.p()). Forced false.
 *    Also keep MigrationService's theme-preview sync (h3.e.b) from pushing
 *    aodType=0 to InspirationThemeProvider while Setting_AodState is panoramic (2).
 *
 * 2) Theme store (com.heytap.themestore 17.22.1 / com.oplus.themestore 17.11.18):
 *    its AOD step after an apply resets Setting_AodState to 0 for themes without
 *    one-shot data. Intercept AodUtils.updateAod before it drops panoramic (2)
 *    to 0 (avoiding a 2 -> 0 -> 2 Settings pulse to SystemUI observers), keeping
 *    the apply-step fallback hook in case another path resets it. An official
 *    one-shot theme that sets 1 (灵感接续) is left alone.
 *
 * 3) com.android.systemui (系统界面 17.99.02+): SmoothTransitionController
 *    .shouldWindowBeTransparent() decides whether the AOD window is see-through
 *    so the lock wallpaper can fade/dim into panoramic AOD and back. It only
 *    returns true for the gallery/graffiti clock styles or a third-party
 *    one-shot service, so with a third-party lock style panoramic shows up
 *    without the transition and the brightness animation. When panoramic AOD
 *    is the current mode (aodType 2 + switch on, not super power saving), force true.
 *    Also clear stale OplusPanoramicAODLightController light-sensor registration
 *    state on wakeup / before a new sleep cycle so panoramic AOD does not get
 *    stuck at screen-on brightness after an interrupted sleep or theme switch.
 *
 * Panoramic only dims the current lock wallpaper; nothing paid is touched.
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "CosFkAod";
    private static final boolean VERBOSE = true;

    private static final String AOD_PKG = "com.oplus.aod";
    private static final String SYSUI_PKG = "com.android.systemui";
    private static final String KEY_STATE = "Setting_AodState";
    private static final int STATE_CLASSIC = 0;
    private static final int STATE_PANORAMIC = 2;

    /**
     * Store builds: fingerprint class + method (only probed, never hooked),
     * the AOD step class + method (fallback), and AodUtils class + update method.
     */
    private static final String[][] STORE_PROFILES = {
        // label, fingerprint class, fingerprint method,
        // AOD step class, AOD step method,
        // AodUtils class, AodUtils update method (boolean, boolean, boolean) -> boolean
        {"heytap-17.22.1", "ep.e", "A1",
                "com.nearme.themespace.resourcemanager.apply.b", "T",
                "com.nearme.themespace.resourcemanager.aod.f", "c"},
        {"oplus-17.11.18", "uc.d", "U0",
                "com.nearme.themespace.resourcemanager.apply.b", "R",
                "vc.e", "c"},
    };

    @Override
    public void handleLoadPackage(LoadPackageParam lp) {
        String pkg = lp.packageName;
        if (AOD_PKG.equals(pkg)) {
            XposedBridge.log(TAG + ": loaded into " + pkg);
            hookAodGate(lp.classLoader);
            hookMigrationAodType(lp.classLoader);
        } else if (SYSUI_PKG.equals(pkg) && SYSUI_PKG.equals(lp.processName)) {
            XposedBridge.log(TAG + ": loaded into " + pkg);
            hookSystemUiTransition(lp.classLoader);
            hookPanoramicLightSensorReset(lp.classLoader);
        } else if ("com.heytap.themestore".equals(pkg) || "com.oplus.themestore".equals(pkg)) {
            XposedBridge.log(TAG + ": loaded into " + pkg + " / " + lp.processName);
            hookStoreAodStep(lp.classLoader);
        }
    }

    // ------------------------------------------------------------ com.oplus.aod

    private static final ThreadLocal<Boolean> IN_MIGRATION_THEME_PREVIEW = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    private static void hookAodGate(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists("Y2.a", cl);
        if (c == null || XposedHelpers.findClassIfExists("com.oplus.aod.util.AodProviderClientCallUtils", cl) == null) {
            XposedBridge.log(TAG + ": aod gate class not found (AOD app updated? re-map needed)");
            return;
        }
        Method m = XposedHelpers.findMethodExactIfExists(c, "k", Context.class);
        if (m == null || m.getReturnType() != boolean.class) {
            XposedBridge.log(TAG + ": Y2.a.k(Context) not found - nothing hooked");
            return;
        }
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (Boolean.TRUE.equals(p.getResult())) {
                    if (VERBOSE) log("aod: third-party gate true -> false");
                    p.setResult(Boolean.FALSE);
                }
            }
        });
        XposedBridge.log(TAG + ": hooked Y2.a.k (third-party panoramic gate)");
    }

    private static void hookMigrationAodType(ClassLoader cl) {
        Class<?> migMgr = XposedHelpers.findClassIfExists("h3.e", cl);
        Class<?> callUtils = XposedHelpers.findClassIfExists("com.oplus.aod.util.AodProviderClientCallUtils", cl);
        if (migMgr == null || callUtils == null
                || XposedHelpers.findClassIfExists("com.oplus.aod.migration.MigrationService", cl) == null) {
            XposedBridge.log(TAG + ": migration sync classes not found - skipping migration aodType guard");
            return;
        }
        Method copyFp = XposedHelpers.findMethodExactIfExists(
                migMgr, "a", String.class, String.class, String.class, Context.class);
        Method preview = XposedHelpers.findMethodExactIfExists(migMgr, "b", Context.class);
        Method changeType = XposedHelpers.findMethodExactIfExists(callUtils, "changeAodType", Context.class, int.class);
        if (copyFp == null || copyFp.getReturnType() != boolean.class
                || preview == null || preview.getReturnType() != void.class
                || changeType == null) {
            XposedBridge.log(TAG + ": migration sync signatures not matched - skipping migration aodType guard");
            return;
        }
        XposedBridge.hookMethod(preview, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                IN_MIGRATION_THEME_PREVIEW.set(Boolean.TRUE);
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                IN_MIGRATION_THEME_PREVIEW.set(Boolean.FALSE);
            }
        });
        XposedBridge.hookMethod(changeType, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!Boolean.TRUE.equals(IN_MIGRATION_THEME_PREVIEW.get())) return;
                if (!(p.args[1] instanceof Integer) || ((Integer) p.args[1]) != STATE_CLASSIC) return;
                Context ctx = (p.args[0] instanceof Context) ? (Context) p.args[0] : null;
                if (ctx == null) return;
                if (readState(ctx) == STATE_PANORAMIC) {
                    if (VERBOSE) log("aod: migration theme preview changeAodType 0 -> 2 (panoramic active)");
                    p.args[1] = STATE_PANORAMIC;
                }
            }
        });
        XposedBridge.log(TAG + ": hooked h3.e.b + AodProviderClientCallUtils.changeAodType (migration panoramic guard)");
    }

    // ------------------------------------------------------- com.android.systemui

    private static volatile WeakReference<Object> lastPanoramicLightCtrl;
    private static volatile long lastPanoramicRegisterMs;

    private static void hookSystemUiTransition(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists("com.oplus.systemui.aod.display.SmoothTransitionController", cl);
        if (c == null) {
            XposedBridge.log(TAG + ": SmoothTransitionController not found - systemui side not hooked");
            return;
        }
        Method m = XposedHelpers.findMethodExactIfExists(c, "shouldWindowBeTransparent");
        if (m == null || m.getReturnType() != boolean.class
                || XposedHelpers.findMethodExactIfExists(c, "isPanoramicAod") == null) {
            XposedBridge.log(TAG + ": shouldWindowBeTransparent/isPanoramicAod not found - systemui side not hooked");
            return;
        }
        final ClassLoader loader = cl;
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (Boolean.TRUE.equals(p.getResult())) return;
                try {
                    if (!(Boolean) XposedHelpers.callMethod(p.thisObject, "isPanoramicAod")) return;
                    if (isSuperPowerSave(loader)) return;
                    if (VERBOSE) log("systemui: panoramic AOD, window transparent false -> true");
                    p.setResult(Boolean.TRUE);
                } catch (Throwable t) {
                    log("systemui hook error: " + t);
                }
            }
        });
        XposedBridge.log(TAG + ": hooked SmoothTransitionController.shouldWindowBeTransparent (panoramic transition)");
    }

    private static void hookPanoramicLightSensorReset(ClassLoader cl) {
        final Class<?> panoramicCls = XposedHelpers.findClassIfExists(
                "com.oplus.systemui.aod.sensor.backlight.OplusPanoramicAODLightController", cl);
        final Class<?> baseCls = XposedHelpers.findClassIfExists(
                "com.oplus.systemui.aod.sensor.backlight.OplusAODLightController", cl);
        if (panoramicCls == null || baseCls == null) {
            XposedBridge.log(TAG + ": OplusPanoramicAODLightController not found - light sensor guard not hooked");
            return;
        }
        Method regMethod = XposedHelpers.findMethodExactIfExists(panoramicCls, "registerLightSensor", String.class);
        Method unregMethod = XposedHelpers.findMethodExactIfExists(panoramicCls, "unregisterLightSensor", String.class);
        if (regMethod == null || unregMethod == null
                || XposedHelpers.findFieldIfExists(panoramicCls, "isLightSensorRegistered") == null
                || XposedHelpers.findFieldIfExists(baseCls, "isLightSensorUpdated") == null) {
            XposedBridge.log(TAG + ": panoramic light sensor fields/methods not matched - light sensor guard not hooked");
            return;
        }
        XposedBridge.hookMethod(regMethod, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    String caller = (p.args != null && p.args.length > 0 && p.args[0] instanceof String)
                            ? (String) p.args[0] : null;
                    boolean fromSleep = "AodSensorManager".equals(caller);
                    boolean registered = XposedHelpers.getStaticBooleanField(panoramicCls, "isLightSensorRegistered");
                    boolean updated = XposedHelpers.getStaticBooleanField(baseCls, "isLightSensorUpdated");
                    long elapsed = android.os.SystemClock.elapsedRealtime() - lastPanoramicRegisterMs;
                    boolean stuckUnupdated = !updated && (lastPanoramicRegisterMs == 0L || elapsed >= 1500L);
                    boolean resetStale = false;
                    if (registered && (fromSleep || stuckUnupdated)) {
                        WeakReference<Object> ref = lastPanoramicLightCtrl;
                        Object prev = ref != null ? ref.get() : null;
                        if (prev != null && prev != p.thisObject) {
                            XposedHelpers.callMethod(prev, "unregisterLightSensor", "CosFkAod_reset_prev");
                        }
                        XposedHelpers.callMethod(p.thisObject, "unregisterLightSensor", "CosFkAod_reset");
                        if (XposedHelpers.getStaticBooleanField(panoramicCls, "isLightSensorRegistered")) {
                            XposedHelpers.setStaticBooleanField(panoramicCls, "isLightSensorRegistered", false);
                        }
                        resetStale = true;
                        if (VERBOSE) log("systemui: reset stale panoramic light sensor before register(" + caller + ")");
                    }
                    if (fromSleep || resetStale) {
                        resetFirstDozeSample(p.thisObject);
                    }
                    if (!registered || resetStale) {
                        p.setObjectExtra("didReg", Boolean.TRUE);
                    }
                } catch (Throwable t) {
                    log("systemui light sensor register guard error: " + t);
                }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (Boolean.TRUE.equals(p.getObjectExtra("didReg"))) {
                    lastPanoramicLightCtrl = new WeakReference<>(p.thisObject);
                    lastPanoramicRegisterMs = android.os.SystemClock.elapsedRealtime();
                }
            }
        });
        XposedBridge.log(TAG + ": hooked OplusPanoramicAODLightController.registerLightSensor (stale sensor guard)");

        Class<?> wakeObsCls = XposedHelpers.findClassIfExists(
                "com.oplus.systemui.aod.display.SmoothTransitionController$mWakefullnessLifeLifecycle$1", cl);
        Method onWake = wakeObsCls != null
                ? XposedHelpers.findMethodExactIfExists(wakeObsCls, "onStartedWakingUp")
                : null;
        if (onWake != null) {
            XposedBridge.hookMethod(onWake, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        WeakReference<Object> ref = lastPanoramicLightCtrl;
                        Object ctrl = ref != null ? ref.get() : null;
                        if (XposedHelpers.getStaticBooleanField(panoramicCls, "isLightSensorRegistered")) {
                            if (ctrl != null) {
                                XposedHelpers.callMethod(ctrl, "unregisterLightSensor", "CosFkAod_wakeup");
                            }
                            if (XposedHelpers.getStaticBooleanField(panoramicCls, "isLightSensorRegistered")) {
                                XposedHelpers.setStaticBooleanField(panoramicCls, "isLightSensorRegistered", false);
                            }
                            lastPanoramicRegisterMs = 0L;
                            if (VERBOSE) log("systemui: unregistered dangling panoramic light sensor on wakeup");
                        }
                        if (ctrl != null) {
                            resetFirstDozeSample(ctrl);
                        }
                    } catch (Throwable t) {
                        log("systemui wakeup light sensor cleanup error: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + ": hooked SmoothTransitionController wakeup observer (light sensor cleanup)");
        } else {
            XposedBridge.log(TAG + ": SmoothTransitionController wakeup observer not found - wakeup cleanup skipped");
        }
    }

    private static void resetFirstDozeSample(Object ctrl) {
        try {
            XposedHelpers.setBooleanField(ctrl, "isFirstDozeBrightness", true);
            XposedHelpers.setIntField(ctrl, "lightSensorUpdateValue", 0);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isSuperPowerSave(ClassLoader cl) {
        try {
            Class<?> o = XposedHelpers.findClass("com.oplus.systemui.qs.observer.SuperPowerSaveSettingsObserver", cl);
            Object comp = XposedHelpers.getStaticObjectField(o, "Companion");
            Object inst = XposedHelpers.callMethod(comp, "getInstance");
            return XposedHelpers.getBooleanField(inst, "isSuperPowerSaveState");
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------- theme store

    private static final ThreadLocal<Integer> STATE_BEFORE = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return -1; }
    };

    private static void hookStoreAodStep(ClassLoader cl) {
        for (String[] pr : STORE_PROFILES) {
            Class<?> fp = XposedHelpers.findClassIfExists(pr[1], cl);
            if (fp == null || !hasMethodNamed(fp, pr[2])) continue;

            boolean hookedAny = false;
            Class<?> aodUtils = XposedHelpers.findClassIfExists(pr[5], cl);
            Method updateAod = aodUtils != null
                    ? XposedHelpers.findMethodExactIfExists(
                            aodUtils, pr[6], boolean.class, boolean.class, boolean.class)
                    : null;
            if (updateAod != null && updateAod.getReturnType() == boolean.class) {
                XposedBridge.hookMethod(updateAod, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        boolean isOneShot = Boolean.TRUE.equals(p.args[0]);
                        boolean hasLockApply = Boolean.TRUE.equals(p.args[1]);
                        boolean forceClose = Boolean.TRUE.equals(p.args[2]);
                        if (isOneShot && hasLockApply && !forceClose) return; // official one-shot (1)
                        if (!hasLockApply && !forceClose) return;
                        if (readState() != STATE_PANORAMIC) return;
                        p.setResult(Boolean.FALSE);
                        keepPanoramicWithoutBounce();
                    }
                });
                XposedBridge.log(TAG + ": profile " + pr[0] + ", hooked " + pr[5] + "." + pr[6] + " (no-bounce AOD guard)");
                hookedAny = true;
            }

            Class<?> mgr = XposedHelpers.findClassIfExists(pr[3], cl);
            Method step = mgr != null ? XposedHelpers.findMethodExactIfExists(mgr, pr[4]) : null;
            if (step != null) {
                XposedBridge.hookMethod(step, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        STATE_BEFORE.set(readState());
                    }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        int before = STATE_BEFORE.get();
                        STATE_BEFORE.set(-1);
                        if (before != STATE_PANORAMIC) return;
                        int now = readState();
                        if (now != STATE_CLASSIC) return; // official one-shot (1) or unchanged
                        restorePanoramic();
                    }
                });
                XposedBridge.log(TAG + ": profile " + pr[0] + ", hooked " + pr[3] + "." + pr[4] + " (AOD step fallback)");
                hookedAny = true;
            }

            if (hookedAny) return;
        }
        XposedBridge.log(TAG + ": no known store build - store side not hooked (panoramic may reset after applying a theme)");
    }

    private static boolean hasMethodNamed(Class<?> c, String name) {
        for (Method m : c.getDeclaredMethods()) if (m.getName().equals(name)) return true;
        return false;
    }

    private static ContentResolver cr() {
        return android.app.AndroidAppHelper.currentApplication().getContentResolver();
    }

    private static int readState() {
        try { return Settings.Secure.getInt(cr(), KEY_STATE, -1); } catch (Throwable t) { return -1; }
    }

    private static int readState(Context ctx) {
        try { return Settings.Secure.getInt(ctx.getContentResolver(), KEY_STATE, -1); } catch (Throwable t) { return -1; }
    }

    private static void keepPanoramicWithoutBounce() {
        try {
            ContentResolver r = cr();
            if (Settings.Secure.getInt(r, "Setting_Aod_ShowWallpaper", 0) != 0) {
                Settings.Secure.putInt(r, "Setting_Aod_ShowWallpaper", 0);
            }
            if (VERBOSE) log("store: skipped Setting_AodState reset to 0 (keeping panoramic)");
            notifyInspirationProvider(r);
        } catch (Throwable t) {
            log("keep panoramic error: " + t);
        }
    }

    private static void restorePanoramic() {
        try {
            ContentResolver r = cr();
            Settings.Secure.putInt(r, KEY_STATE, STATE_PANORAMIC);
            Settings.Secure.putInt(r, "Setting_Aod_ShowWallpaper", 0);
            log("store reset AOD to classic, restored panoramic");
            notifyInspirationProvider(r);
        } catch (Throwable t) {
            log("restore FAILED: " + t);
        }
    }

    private static void notifyInspirationProvider(ContentResolver r) {
        try {
            Bundle b = new Bundle();
            b.putInt("aodType", STATE_PANORAMIC);
            r.call(android.net.Uri.parse("content://com.oplus.wallpapers.InspirationThemeProvider"),
                    "aod_change_type", null, b);
            log("notified InspirationThemeProvider aod_change_type=2");
        } catch (Throwable t) {
            log("notify failed (re-pick 全景沉浸 once): " + t);
        }
    }

    private static void log(String s) {
        XposedBridge.log(TAG + ": " + s);
    }
}
