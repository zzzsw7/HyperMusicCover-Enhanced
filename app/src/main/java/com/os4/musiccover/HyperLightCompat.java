package com.os4.musiccover;

import android.content.res.Configuration;
import android.graphics.Insets;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;

/**
 * Compatibility bridge for HyperLight's unlocked lockscreen-integrated notification centre
 * ("通知锁屏一体" / 一体化控制中心).
 *
 * <p>HyperLight pulls the real {@code keyguardRootView} and the lockscreen
 * {@code NotificationStackScrollLayout} down while the phone stays unlocked: it keeps
 * {@code KeyguardManager.isKeyguardLocked()} at false, sets
 * {@code NotificationStackScrollLayout.setStatusBarState(1)} and
 * {@code KeyguardPanelViewController.interceptInvisible = true}, and hides
 * {@code keyguard_foreground_layer}. Without bridging those native SystemUI signals every
 * part of this module - cover, clock collapse, media card, lyrics, super islands - reads the
 * phone as unlocked and hides itself.
 *
 * <p>No HyperLight symbol is referenced: detection uses standard SystemUI classes and fields
 * only, and everything is gated behind {@link Main#sHyperLightCompat}.
 */
final class HyperLightCompat {

    private HyperLightCompat() {}

    private static final String TAG = "[MCHLCompat] ";
    private static final String CLS_NSSL =
            "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout";
    private static final String CLS_KG_PANEL =
            "com.android.keyguard.panel.KeyguardPanelViewController";

    /** Pixel tolerance around resting origin (0, 0) for treating the panel as settled open. */
    static final float SETTLED_SLOP_PX = 2f;

    private static volatile WeakReference<Object> sPanel;
    private static volatile WeakReference<View> sNssl;
    private static volatile WeakReference<View> sRoot;
    private static volatile int sNsslBarState;
    private static volatile boolean sActive;
    private static volatile boolean sLandscape;
    private static volatile float sTranslationX;
    private static volatile float sTranslationY;
    private static volatile float sRootAlpha = 1f;
    private static volatile int sRootHeight;
    private static volatile int sScreenWidth;
    private static volatile int sSafeLeft;
    private static volatile int sSafeRight;

    private static volatile Class<?> sPanelCls;
    private static volatile Field sInterceptField;
    private static volatile Field sRootField;

    private static ViewTreeObserver sPreDrawVto;
    private static ViewTreeObserver.OnPreDrawListener sPreDrawListener;
    private static boolean sPostPending;
    private static boolean sHooksInstalled;

    private static final Runnable REEVAL_TASK = () -> {
        sPostPending = false;
        reevaluate("post");
    };

    // ------------------------------------------------------------------ hooks

    static void install(ClassLoader cl) {
        if (sHooksInstalled) return;
        sHooksInstalled = true;

        try {
            Class<?> nssl = Xp.findClass(CLS_NSSL, cl);
            Xp.hookAll(nssl, "setStatusBarState", chain -> {
                Object[] args = chain.getArgs().toArray();
                if (args.length == 1 && args[0] instanceof Integer) {
                    if (chain.getThisObject() instanceof View) {
                        sNssl = new WeakReference<>((View) chain.getThisObject());
                    }
                    sNsslBarState = (Integer) args[0];
                }
                Object res = chain.proceed();
                if (enabled()) {
                    reevaluate("nsslBarState=" + sNsslBarState);
                    if (!Main.realKeyguardLocked() && sNsslBarState == 1) {
                        ensurePreDraw();
                        scheduleReevaluate();
                    }
                }
                return res;
            });
            Xp.log(TAG + "hooked NSSL.setStatusBarState");
        } catch (Throwable t) {
            Xp.w(TAG + "NSSL.setStatusBarState hook unavailable: " + t);
        }

        try {
            Class<?> panelCls = Xp.findClass(CLS_KG_PANEL, cl);
            Xp.hookAllConstructors(panelCls, chain -> {
                Object res = chain.proceed();
                noteKeyguardPanel(chain.getThisObject());
                return res;
            });
            Xp.hookAll(panelCls, "updateVisibility", chain -> {
                noteKeyguardPanel(chain.getThisObject());
                Object res = chain.proceed();
                if (enabled()) reevaluate("updateVisibility");
                return res;
            });
            Xp.log(TAG + "hooked KeyguardPanelViewController");
        } catch (Throwable t) {
            Xp.w(TAG + "KeyguardPanelViewController hook unavailable: " + t);
        }
    }

    /** Records the host's KeyguardPanelViewController instance whenever any hook observes it. */
    static void noteKeyguardPanel(Object panel) {
        if (panel == null) return;
        WeakReference<Object> ref = sPanel;
        if (ref == null || ref.get() != panel) {
            sPanel = new WeakReference<>(panel);
        }
        resolvePanelFields(panel.getClass());
        View root = readPanelRoot(panel);
        if (root != null) {
            WeakReference<View> rRef = sRoot;
            if (rRef == null || rRef.get() != root) {
                sRoot = new WeakReference<>(root);
            }
        }
    }

    // ------------------------------------------------------------------ public state

    static boolean enabled() {
        return Main.sHyperLightCompat;
    }

    /** True only while compat is active on an unlocked lockscreen. */
    static boolean active() {
        return !Main.realKeyguardLocked() && Main.sHyperLightCompat && sActive;
    }

    /** True once the unlocked lockscreen shade has settled at rest (not pulling or switching). */
    static boolean isSettledOpen() {
        return active() && isWithinSettledBounds(sTranslationX, sTranslationY);
    }

    static boolean isLandscape() {
        return active() && sLandscape;
    }

    static float rootTranslationX() {
        return active() ? sTranslationX : 0f;
    }

    static float rootTranslationY() {
        return active() ? sTranslationY : 0f;
    }

    static float rootAlpha() {
        return active() ? sRootAlpha : 1f;
    }

    static View keyguardRootView() {
        WeakReference<View> ref = sRoot;
        View v = ref == null ? null : ref.get();
        if (v != null && v.isAttachedToWindow()) return v;
        Object panel = currentPanel();
        if (panel != null) {
            v = readPanelRoot(panel);
            if (v != null) {
                sRoot = new WeakReference<>(v);
                return v;
            }
        }
        v = findKeyguardRootFromContainer();
        if (v != null) sRoot = new WeakReference<>(v);
        return v;
    }

    // ------------------------------------------------------------------ pure logic

    static boolean computeActive(boolean compatEnabled, boolean realLocked,
                                 boolean hasPanel, boolean interceptInvisible,
                                 int nsslBarState, boolean rootShown) {
        if (!compatEnabled || realLocked) return false;
        if (hasPanel) return interceptInvisible;
        return nsslBarState == 1 && rootShown;
    }

    static boolean isWithinSettledBounds(float tx, float ty) {
        return Math.abs(tx) < SETTLED_SLOP_PX && Math.abs(ty) < SETTLED_SLOP_PX;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : v > 1f ? 1f : v;
    }

    // ------------------------------------------------------------------ evaluation & transitions

    static void onSettingChanged(boolean on) {
        if (!on) {
            stopPreDraw();
            if (sActive) setActive(false, "setting-off");
            return;
        }
        reevaluate("setting-on");
    }

    static void onRealKeyguardChanged(boolean realLocked) {
        if (realLocked) {
            stopPreDraw();
            if (sActive) setActive(false, "real-keyguard");
            return;
        }
        reevaluate("real-unlocked");
    }

    private static void scheduleReevaluate() {
        if (sPostPending) return;
        sPostPending = true;
        Main.main().post(REEVAL_TASK);
    }

    static void reevaluate(String why) {
        boolean compatOn = Main.sHyperLightCompat;
        boolean realLocked = Main.realKeyguardLocked();
        Object panel = currentPanel();
        boolean hasPanel = panel != null && sInterceptField != null;
        boolean intercept = hasPanel && readInterceptInvisible(panel);
        View root = keyguardRootView();
        boolean rootShown = root != null && root.isShown();

        if (!realLocked && compatOn && (intercept || sNsslBarState == 1 || sActive)) {
            ensurePreDraw();
        } else {
            stopPreDraw();
        }

        if (root != null) readRootMetrics(root);

        boolean next = computeActive(compatOn, realLocked, hasPanel, intercept, sNsslBarState, rootShown);
        if (next != sActive) setActive(next, why);
    }

    private static void setActive(boolean now, String why) {
        sActive = now;
        Xp.log(TAG + (now ? "entered" : "exited") + " (" + why + ")");
        if (now) {
            ensurePreDraw();
            // The lock screen's own pieces were torn down when the phone unlocked; ask each of
            // them to come back, in the state it would hold on a real lock screen.
            runCatching("clock", () -> ClockCollapse.enter(false, false, "hyperlight-nc"));
            runCatching("card", CoverCardLayer::refresh);
            runCatching("islands", () -> LockIslands.INSTANCE.refreshForCompat());
            runCatching("mini", MiniPlayerRuntime::refresh);
        } else {
            stopPreDraw();
            runCatching("clock", () -> ClockCollapse.release("hyperlight-nc-exit"));
            runCatching("card", CoverCardLayer::hideNow);
            runCatching("islands", () -> LockIslands.INSTANCE.onCompatExited());
            runCatching("mini", MiniPlayerRuntime::refresh);
        }
    }

    private static void runCatching(String what, Runnable body) {
        try {
            body.run();
        } catch (Throwable t) {
            Xp.w(TAG + "compat step '" + what + "' failed: " + t);
        }
    }

    // ------------------------------------------------------------------ pre-draw watcher

    private static void ensurePreDraw() {
        View root = keyguardRootView();
        if (root == null || !root.isAttachedToWindow()) return;
        ViewTreeObserver vto = root.getViewTreeObserver();
        if (vto == null || !vto.isAlive()) return;
        if (sPreDrawVto == vto && sPreDrawListener != null) return;
        stopPreDraw();
        sPreDrawListener = () -> {
            onPreDrawTick(root);
            return true;
        };
        sPreDrawVto = vto;
        vto.addOnPreDrawListener(sPreDrawListener);
    }

    private static void stopPreDraw() {
        try {
            if (sPreDrawVto != null && sPreDrawListener != null && sPreDrawVto.isAlive()) {
                sPreDrawVto.removeOnPreDrawListener(sPreDrawListener);
            }
        } catch (Throwable ignored) {
        }
        sPreDrawVto = null;
        sPreDrawListener = null;
    }

    private static void onPreDrawTick(View root) {
        if (!enabled() || Main.realKeyguardLocked()) {
            if (sActive) setActive(false, "predraw-guard");
            else stopPreDraw();
            return;
        }
        Object panel = currentPanel();
        boolean hasPanel = panel != null && sInterceptField != null;
        boolean intercept = hasPanel && readInterceptInvisible(panel);
        readRootMetrics(root);
        boolean next = computeActive(true, false, hasPanel, intercept, sNsslBarState, root.isShown());
        if (next != sActive) {
            setActive(next, "predraw");
            return;
        }
        if (!next && sNsslBarState != 1 && !intercept) stopPreDraw();
    }

    private static void readRootMetrics(View root) {
        sTranslationX = root.getTranslationX();
        sTranslationY = root.getTranslationY();
        sRootAlpha = root.getAlpha() * root.getTransitionAlpha();
        sRootHeight = root.getHeight();
        sScreenWidth = root.getResources().getDisplayMetrics().widthPixels;
        boolean prevLandscape = sLandscape;
        sLandscape = root.getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        WindowInsets insets = root.getRootWindowInsets();
        if (insets != null) {
            android.view.DisplayCutout cutout = insets.getDisplayCutout();
            Insets sys = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            int cutL = cutout != null ? cutout.getSafeInsetLeft() : 0;
            int cutR = cutout != null ? cutout.getSafeInsetRight() : 0;
            sSafeLeft = Math.max(cutL, sys.left);
            sSafeRight = Math.max(cutR, sys.right);
        }
        if (sActive && prevLandscape != sLandscape) {
            runCatching("card", CoverCardLayer::refresh);
        }
    }

    // ------------------------------------------------------------------ reflection & lifecycle

    private static Object currentPanel() {
        WeakReference<Object> ref = sPanel;
        return ref == null ? null : ref.get();
    }

    private static void resolvePanelFields(Class<?> cls) {
        if (sPanelCls == cls) return;
        sPanelCls = cls;
        sInterceptField = findField(cls, "interceptInvisible");
        sRootField = findField(cls, "keyguardRootView");
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static boolean readInterceptInvisible(Object panel) {
        Field f = sInterceptField;
        if (panel == null || f == null) return false;
        try {
            return f.getBoolean(panel);
        } catch (Throwable t) {
            return false;
        }
    }

    private static View readPanelRoot(Object panel) {
        Field f = sRootField;
        if (panel == null || f == null) return null;
        try {
            Object v = f.get(panel);
            return v instanceof View ? (View) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static View findKeyguardRootFromContainer() {
        View c = Main.sContainer;
        if (c == null) return null;
        int id = c.getResources().getIdentifier("keyguard_root_view", "id", "com.android.systemui");
        if (id == 0) return null;
        for (Object p = c; p instanceof View; p = ((View) p).getParent()) {
            if (((View) p).getId() == id) return (View) p;
        }
        return null;
    }

    static void retire() {
        try {
            Main.main().removeCallbacks(REEVAL_TASK);
        } catch (Throwable ignored) {
        }
        sPostPending = false;
        stopPreDraw();
        if (sActive) setActive(false, "retire");
        sNsslBarState = 0;
        sTranslationX = 0f;
        sTranslationY = 0f;
        sRootAlpha = 1f;
        sLandscape = false;
    }

    static String describe() {
        Object panel = currentPanel();
        boolean hasPanel = panel != null && sInterceptField != null;
        boolean intercept = hasPanel && readInterceptInvisible(panel);
        View root = keyguardRootView();
        return "enabled=" + enabled()
                + " active=" + active()
                + " rawActive=" + sActive
                + " settled=" + isSettledOpen()
                + " landscape=" + sLandscape
                + " realLocked=" + Main.realKeyguardLocked()
                + " hasPanel=" + hasPanel
                + " interceptInvisible=" + intercept
                + " nsslBarState=" + sNsslBarState
                + " root=" + (root == null ? "null" : "shown=" + root.isShown()
                        + " tx=" + (int) sTranslationX + " ty=" + (int) sTranslationY
                        + " h=" + sRootHeight);
    }
}
