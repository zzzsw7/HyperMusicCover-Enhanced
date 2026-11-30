package com.os4.musiccover

import android.os.SystemClock
import android.view.View
import java.util.WeakHashMap

/**
 * Keeps the always-on display quiet.
 *
 * The lock screen's shade is redrawn about 130 times a second in the always-on display although
 * nothing on it changes, and the views asking for those frames are the dynamic island's own
 * (measured 2026-11-30 with a tally on `View.invalidate`: DynamicIslandBackgroundView 3/s,
 * DynamicIslandContentView 2/s, the container it draws into 4.4/s - by far the largest share,
 * while the module's own views only accounted for a few). In doze that island is a still pill, so
 * its invalidations are let through at most once a second per view: a track change still reaches
 * the pill within that second, and the shade is no longer dragged into a redraw every frame.
 *
 * `debug.musiccover.aod_freeze=0` turns it off, so the change can be measured against itself.
 */
internal object AodRedraw {
    private const val PROP = "debug.musiccover.aod_freeze"
    private const val MIN_GAP_MS = 1000L
    private val last = WeakHashMap<View, Long>()
    private var propAt = 0L
    private var on = true

    fun install() {
        runCatching {
            Xp.hookAll(View::class.java, "invalidate") { chain ->
                if (on() && !Main.screenOnCached()) {
                    val view = chain.thisObject as? View
                    if (view != null && island(view) && !due(view)) return@hookAll null
                }
                chain.proceed()
            }
        }.onFailure { Xp.w("AOD redraw: hook failed: $it") }
    }

    /** The dynamic island's own views, wherever they sit in its hierarchy. */
    private fun island(view: View): Boolean {
        var type: Class<*>? = view.javaClass
        while (type != null) {
            if (type.name.startsWith("miui.systemui.dynamicisland")) return true
            type = type.superclass
        }
        return false
    }

    /** At most one invalidation a second per view. */
    private fun due(view: View): Boolean {
        val now = SystemClock.uptimeMillis()
        val previous = last[view] ?: 0L
        if (now - previous < MIN_GAP_MS) return false
        last[view] = now
        return true
    }

    private fun on(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - propAt >= 1000L) {
            propAt = now
            on = runCatching {
                val props = Class.forName("android.os.SystemProperties")
                val raw = props.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, PROP, "1") as? String
                raw != "0"
            }.getOrDefault(true)
        }
        return on
    }
}
