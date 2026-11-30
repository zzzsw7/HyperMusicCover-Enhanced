package com.os4.musiccover

import android.os.SystemClock
import android.view.View

/**
 * Temporary: which view redraws while the screen is off, and what it is called.
 *
 * `op inval --ei ms N` arms a window, `op inval` prints what was seen, including one view's
 * `toString()` (which carries its id) and its parent chain. It exists to name the view that keeps
 * asking for a frame in the always-on display (2026-11-30) and goes once that is answered.
 */
internal object InvalidateProbe {
    private val counts = HashMap<String, Int>()
    private val names = HashMap<String, String>()
    private var until = 0L
    private var armedAt = 0L

    fun install() {
        runCatching {
            Xp.hookAll(View::class.java, "invalidate") { chain ->
                if (SystemClock.uptimeMillis() < until) {
                    val view = chain.thisObject as? View
                    if (view != null) {
                        val key = view.javaClass.name
                        val count = (counts[key] ?: 0) + 1
                        counts[key] = count
                        if (count == 4) names[key] = describe(view)
                    }
                }
                chain.proceed()
            }
        }.onFailure { Xp.w("invalidate probe failed: $it") }
    }

    private fun describe(view: View): String {
        val chain = StringBuilder()
        var parent: android.view.ViewParent? = view.parent
        var depth = 0
        while (parent != null && depth < 4) {
            val v = parent as? View ?: break
            chain.append(" / ").append(v.javaClass.simpleName)
            parent = v.parent
            depth++
        }
        return view.toString() + chain
    }

    @JvmStatic fun arm(ms: Long) {
        counts.clear()
        names.clear()
        armedAt = SystemClock.uptimeMillis()
        until = armedAt + ms
        Xp.log("MCInval: counting for ${ms}ms")
    }

    @JvmStatic fun report(): String {
        if (armedAt == 0L) return "not armed"
        val elapsed = (SystemClock.uptimeMillis() - armedAt).coerceAtLeast(1L)
        val total = counts.values.sum()
        val top = counts.entries.sortedByDescending { it.value }.take(4)
            .joinToString(" | ") { "${it.key}=${it.value}" }
        val detail = counts.entries.sortedByDescending { it.value }.take(2)
            .joinToString(" ;; ") { "${it.key} <= ${names[it.key] ?: "-"}" }
        val rate = String.format(java.util.Locale.US, "%.1f", total * 1000f / elapsed)
        val text = "MCInval: $total in ${elapsed}ms ($rate/s): $top ;; $detail"
        Xp.log(text)
        return text
    }
}
