package com.os4.musiccover

import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewParent
import android.widget.TextView
import java.util.WeakHashMap

/**
 * Read-only: which text view actually draws a long line, for the banded sweep (2026-11-30).
 *
 * The lock screen card keeps more than one set of labels, and the ones a card holder hands the
 * module are not necessarily the ones on screen - a band applied to the wrong view is invisible.
 * With `debug.musiccover.scroll_debug=1` this logs every text view that draws a long line (once
 * per two seconds per view), so the drawn view can be compared with the one the module holds.
 *
 * Nothing runs while the property is empty: the first thing every draw does is read a cached
 * boolean. Delete this file and its one call in [MediaCardRuntime.install] when it has served.
 */
internal object ScrollProbe {
    private var on = false
    private var readAt = 0L
    private val last = WeakHashMap<TextView, Long>()

    fun install() {
        runCatching {
            Xp.hookAll(TextView::class.java, "onDraw") { chain ->
                val view = chain.thisObject as? TextView
                if (view != null && enabled() && view.isShown) note(view)
                chain.proceed()
            }
        }.onFailure { Xp.w("scroll probe failed: $it") }
    }

    private fun enabled(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - readAt >= 1000L) {
            readAt = now
            on = runCatching {
                val props = Class.forName("android.os.SystemProperties")
                val raw = props.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, "debug.musiccover.scroll_debug", "") as? String
                raw == "1"
            }.getOrDefault(false)
        }
        return on
    }

    private fun note(view: TextView) {
        val text = view.text?.toString() ?: return
        if (text.length < 15) return
        val now = SystemClock.uptimeMillis()
        if ((last[view] ?: 0L) + 2000L > now) return
        last[view] = now
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val chain = StringBuilder()
        var parent: ViewParent? = view.parent
        var depth = 0
        while (parent != null && depth < 4) {
            val v = parent as? View ?: break
            chain.append('/').append(v.javaClass.simpleName).append('[').append(v.left).append(',')
                .append(v.top).append(" sx=").append(v.scrollX).append(" a=").append(v.alpha).append(']')
            parent = v.parent
            depth++
        }
        Xp.log("MCScroll draw ${view.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(view))}" +
            " w=${view.width} pad=${view.paddingLeft},${view.paddingRight} sx=${view.scrollX}" +
            " clip=${view.clipBounds} ell=${view.ellipsize} sel=${view.isSelected}" +
            " at=${loc[0]},${loc[1]} len=${text.length} chain=$chain")
    }
}
