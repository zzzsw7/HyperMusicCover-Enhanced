package com.os4.musiccover

import android.os.SystemClock
import android.view.View

/**
 * Temporary: which view redraws while the screen is off, counted per class and instance.
 *
 * `op inval --ei ms N` arms a window, `op inval` prints what was seen. Only a tally - it exists to
 * attribute the ~11% of a core SystemUI spends in the always-on display with a media session
 * present (2026-11-30), and goes once that is answered.
 */
internal object InvalidateProbe {
    private val counts = HashMap<String, Int>()
    private var until = 0L
    private var armedAt = 0L

    fun install() {
        runCatching {
            Xp.hookAll(View::class.java, "invalidate") { chain ->
                if (SystemClock.uptimeMillis() < until) {
                    val view = chain.thisObject as? View
                    if (view != null) {
                        val parent = (view.parent as? View)?.javaClass?.simpleName ?: "-"
                        val key = view.javaClass.name + " in " + parent + "#" +
                            Integer.toHexString(System.identityHashCode(view)).take(5)
                        counts[key] = (counts[key] ?: 0) + 1
                    }
                }
                chain.proceed()
            }
        }.onFailure { Xp.w("invalidate probe failed: $it") }
    }

    @JvmStatic fun arm(ms: Long) {
        counts.clear()
        armedAt = SystemClock.uptimeMillis()
        until = armedAt + ms
        Xp.log("MCInval: counting for ${ms}ms")
    }

    @JvmStatic fun report(): String {
        if (armedAt == 0L) return "not armed"
        val elapsed = (SystemClock.uptimeMillis() - armedAt).coerceAtLeast(1L)
        val total = counts.values.sum()
        val top = counts.entries.sortedByDescending { it.value }.take(10)
            .joinToString(", ") { "${it.key}=${it.value}" }
        return "MCInval: ${total} invalidations in ${elapsed}ms " +
            "(${"%.1f".format(total * 1000f / elapsed)}/s): $top"
    }
}
