// SPDX-License-Identifier: Apache-2.0
package com.os4.musiccover

import android.content.Context
import android.view.View
import android.widget.ImageView

import com.os4.musiccover.hl.HyperLightSoftGlassClient

/**
 * Dress a pill or a shortcut disc straight from SystemUI's own notification-row material.
 *
 * <p>The recipe replay ([MiniPlayerRuntime.material]) copies whatever calls the media card's
 * effect makes, and that card's background is a dark element - `#99000000` - tinting a blur an
 * ancestor provides. On the lock screen that reads darker than the notification rows beside it,
 * and the container's blur radius was scaled a second time on the way through.
 *
 * <p>This path does what a notification row does: the blend from `notification_element_blend_*`,
 * the soft glass array from `notification_glass_params_*`, `setMiViewMaterialTypeCompat(1)` and
 * an SDF bound, with no background drawable at all. `shadeGlass` picks the shade's brighter
 * parameter set instead of the keyguard's (HyperLight's glass unification, when off, leaves the
 * keyguard on its darker set).
 *
 * <p>Every reflection here is by name. A renamed resource or a changed signature throws, and
 * [dress] returns false: the caller keeps its recipe replay, so a ROM change costs the look,
 * never a crash.
 */
internal object IslandMaterialDirect {

    private const val SYS = "com.android.systemui"
    private const val GLASS_LEN = 42

    @Volatile private var loggedShape = ""

    /** True when the element now wears the direct material; false to fall back to the recipe. */
    fun dress(view: ImageView, classLoader: ClassLoader, shadeGlass: Boolean, effect: String?): Boolean =
        runCatching {
            // HyperLight 的官方柔光玻璃 API：参数（含用户滑杆/预设/场景亮度/doze 插值）由 HL 给，
            // 打过 0x484C5347 标记后它也不会再改写这个 View。拿不到快照（没装 HL、关着柔光、
            // 协议不认）就走下面的直读资源那条，行为与之前一致。
            if (shadeGlass && applySoftGlassApi(view)) return@runCatching true
            val ctx = view.context
            val res = ctx.resources
            // The element only tints and shapes a blur that an ancestor provides. Without this
            // the pill is the tint alone - flat and lighter than the notification rows beside
            // it, which is what the recipe replay was doing for the container as well.
            prepareContainer(view, classLoader)
            fun id(type: String, name: String): Int =
                res.getIdentifier(name, type, SYS).also { require(it != 0) { "no $type/$name" } }

            val miBlur = Class.forName("com.miui.systemui.util.MiBlurCompat", false, classLoader)
            val miGlass = Class.forName("com.miui.systemui.util.MiGlassCompat", false, classLoader)
            val util = Class.forName(
                "com.android.systemui.statusbar.notification.utils.NotificationUtil", false, classLoader)

            val blurOpened = miBlur.getDeclaredMethod("getBackgroundBlurOpened", Context::class.java)
                .apply { isAccessible = true }.invoke(null, ctx) as? Boolean ?: true
            require(blurOpened) { "background blur closed" }

            val name = effect.orEmpty()
            val fullAod = name.contains("FullAod")
            val onKeyguard = name.contains("OnKeyguard")
            val glass = name.isEmpty() || name.contains("Glass")

            // Whatever the element wore before goes first, the way the binder clears an effect.
            miBlur.getDeclaredMethod("setMiViewBlurModeCompat", Int::class.javaPrimitiveType, View::class.java)
                .apply { isAccessible = true }.invoke(null, 0, view)
            miBlur.getDeclaredMethod("clearMiBackgroundBlendColorCompat", View::class.java)
                .apply { isAccessible = true }.invoke(null, view)
            miGlass.getDeclaredMethod("setMiGlassCompat", View::class.java, FloatArray::class.java)
                .apply { isAccessible = true }.invoke(null, view, FloatArray(GLASS_LEN))
            miGlass.getDeclaredMethod("setMiViewMaterialTypeCompat", Int::class.javaPrimitiveType, View::class.java)
                .apply { isAccessible = true }.invoke(null, 0, view)

            view.setImageDrawable(null)
            view.background = null

            // The row's tint. The keyguard's blend is the darker one; the shade's is what
            // HyperLight's glass unification hands the rows pulled down over the lock screen.
            val prefix = if (shadeGlass) "notification_element_blend_shade"
                         else if (onKeyguard && !fullAod) "notification_element_blend_keyguard"
                         else "notification_element_blend_shade"
            val c1 = res.getColor(id("color", "${prefix}_color_1"), ctx.theme)
            val m1 = res.getInteger(id("integer", "${prefix}_mode_1"))
            val c2 = res.getColor(id("color", "${prefix}_color_2"), ctx.theme)
            val m2 = res.getInteger(id("integer", "${prefix}_mode_2"))

            miGlass.getDeclaredMethod("setMiViewMaterialTypeCompat", Int::class.javaPrimitiveType, View::class.java)
                .apply { isAccessible = true }.invoke(null, 0, view)
            util.getDeclaredMethod("applyElementViewBlend", Context::class.java, View::class.java,
                Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(null, ctx, view, true, c1, m1, c2, m2, false)

            if (glass) {
                val array = when {
                    fullAod -> "notification_glass_params_full_aod"
                    shadeGlass || !onKeyguard -> "notification_glass_params_normal"
                    else -> "notification_glass_params_on_keyguard"
                }
                val raw = res.getStringArray(id("array", array))
                val params = FloatArray(raw.size) { raw[it].toFloat() }
                miGlass.getDeclaredMethod("setMiGlassCompat", View::class.java, FloatArray::class.java)
                    .apply { isAccessible = true }.invoke(null, view, params)
                miGlass.getDeclaredMethod("setMiViewMaterialTypeCompat", Int::class.javaPrimitiveType, View::class.java)
                    .apply { isAccessible = true }.invoke(null, 1, view)
                sdf(view, classLoader)
            }
            val shape = (if (shadeGlass) "shade" else "keyguard") + "/" + (effect ?: "none")
            if (loggedShape != shape) {
                loggedShape = shape
                Xp.log("MCMini: island direct tint=$prefix glass=$glass effect=$name")
            }
            true
        }.getOrDefault(false)

    // ---- HyperLight SFG API ----

    @Volatile private var sfgClient: HyperLightSoftGlassClient? = null
    @Volatile private var sfgStarted = false
    @Volatile private var sfgLastFetch = 0L
    @Volatile private var sfgNote = ""
    @Volatile private var sfgLastApplied = 0L

    private fun sfgClient(context: Context): HyperLightSoftGlassClient? {
        if (sfgStarted) return sfgClient
        synchronized(this) {
            if (sfgStarted) return sfgClient
            sfgStarted = true
            sfgClient = runCatching {
                HyperLightSoftGlassClient(
                    context.applicationContext,
                    BuildConfig.APPLICATION_ID,
                    "HyperMusicCover-Enhanced",
                    BuildConfig.VERSION_NAME,
                ) {
                    // 用户在 HyperLight 里拖了滑杆/换了预设：整套重新穿一次。
                    runCatching { MiniPlayerRuntime.refresh() }
                }.also { it.start() }
            }.getOrNull()
        }
        return sfgClient
    }

    /** True when HyperLight's own parameters were applied; false to fall back to the resources. */
    private fun applySoftGlassApi(view: ImageView): Boolean = runCatching {
        val client = sfgClient(view.context) ?: return false
        var snap: HyperLightSoftGlassClient.Snapshot? = client.getSnapshot()
        if (snap == null || !snap.available) {
            // 第一次用、或 HyperLight 的 :api 进程还没回快照（重启 SystemUI 后就是这样）：
            // 同步要一次，限频 1s —— 否则一直拿着空快照，锁屏亮屏后就回落成默认材质了。
            val now = android.os.SystemClock.uptimeMillis()
            if (now - sfgLastFetch >= 1000L) {
                sfgLastFetch = now
                snap = runCatching { client.refreshNow() }.getOrNull() ?: snap
            }
        }
        val snapshot = snap ?: return false
        val note = "available=" + snapshot.available + " enabled=" + snapshot.softGlassEnabled +
                " blur=" + snapshot.glassBlurPercent + " rev=" + snapshot.revision
        if (sfgNote != note) {
            sfgNote = note
            Xp.log("MCMini: sfg " + note)
        }
        if (!snapshot.available || !snapshot.softGlassEnabled) return false
        // AOD 里是 1；退出 AOD 后由 MiniPlayerRuntime 用一个 300ms 的插值把它退回 0，
        // 让岛的亮度跟系统通知条的 dim 渐变同一条曲线，而不是一步跳到清醒参数。
        // 只有"还在 AOD（屏幕没亮）"才算 AOD；亮屏后即使 aodActive 没来得及复位，
        // 也按唤醒插值走，免得一直停在 AOD 的暗参数上。
        // 屏幕灭着才算 AOD；屏幕一亮，取"系统 doze 量"和"亮屏后 300ms 的时间衰减"里更小的那个，
        // 所以即使 doze 回调没来，最多 300ms 也会回到清醒参数。
        val doze = if (!Main.screenOn()) 1f
        else minOf(
            MiniPlayerScene.systemDozeAmount.coerceIn(0f, 1f),
            MiniPlayerRuntime.aodWakeFractionNow(),
        )
        val tuned = client.tuneGlassParams(
            null,
            HyperLightSoftGlassClient.Scene.LOCKSCREEN,
            HyperLightSoftGlassClient.Tint.NOTIFICATION,
            doze,
            false,
            true,
        )
        val blur = client.tuneGlassBlurRadius(36, 500)
        val background = client.tuneBackgroundBlurRadius(100)
        // 每次都重新下发：AOD 的 dim、亮屏的恢复都会改写这个 View 的材质，而参数哈希没变，
        // 用 shouldApplyGlass 跳过的话就会停在被改写后的样子（亮屏后"回落成默认"就是这么来的）。
        HyperLightSoftGlassClient.applySystemGlass(view, tuned, blur[0], blur[1], background)
        val now2 = android.os.SystemClock.uptimeMillis()
        if (now2 - sfgLastApplied >= 2000L) {
            sfgLastApplied = now2
            Xp.log("MCMini: sfg applied b34=" + tuned[34] + " doze=" + doze + " " + view.width + "x" + view.height)
        }
        true
    }.getOrDefault(false)

    /**
     * Make the element's parent the blur container the row's material expects, the way
     * NotificationUtil.applyContainerViewBlur does for a notification card.
     */
    private fun prepareContainer(view: ImageView, classLoader: ClassLoader) {
        val container = view.parent as? View ?: return
        val ctx = view.context
        val res = ctx.resources
        runCatching {
            Class.forName("com.android.systemui.statusbar.notification.utils.NotificationUtil",
                false, classLoader)
                .getMethod("applyContainerViewBlur", Context::class.java, View::class.java,
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType)
                .invoke(null, ctx, container, 0, 0, false)
        }
        runCatching {
            val small = res.getIdentifier("notification_glass_small_blur_max_radius", "dimen", SYS)
            val big = res.getIdentifier("notification_glass_big_blur_max_radius", "dimen", SYS)
            if (small != 0 && big != 0) {
                View::class.java.getMethod("setMiGlassBlurRadius",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(container, res.getDimensionPixelSize(small), res.getDimensionPixelSize(big))
            }
        }
        runCatching {
            Class.forName("miuix.core.util.MiuiBlurUtils", false, classLoader)
                .getMethod("setMiBlurWinType", View::class.java).invoke(null, container)
        }
    }

    /** The glass draws through an SDF surface; a pill wider than the row's bound loses its rim. */
    private fun sdf(view: View, classLoader: ClassLoader) {
        runCatching {
            val dm = view.resources.displayMetrics
            val maxW = maxOf(view.width, dm.widthPixels).toFloat()
            val maxH = maxOf(view.height, (200f * dm.density).toInt()).toFloat()
            Class.forName("com.miui.systemui.util.MiGlassCompat", false, classLoader)
                .getDeclaredMethod("setMiGlassSdfMaxSizeCompat", View::class.java,
                    Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(null, view, maxW, maxH)
        }
    }
}
