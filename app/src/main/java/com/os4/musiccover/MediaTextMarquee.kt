package com.os4.musiccover

import android.graphics.Rect
import android.os.SystemClock
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * A song label that sweeps its own line through a **symmetrically narrowed band**.
 *
 * ## Why
 *
 * `TextView.setEllipsize(MARQUEE)` lays an over-long line out from the view's own left edge, so
 * arming it dragged the card's centred title off centre the moment the screen came on, while the
 * always-on display - where the marquee is paused - still had it centred (user, 2026-11-30: "the
 * song name is not centred with scrolling song info on, screen on").
 *
 * The line is therefore swept inside a band in the middle of the label (user, 2026-11-30: "let it
 * scroll inside a symmetric, inset band; the direction is fine"): symmetric paddings move the
 * line's start to the band's left edge, the view is clipped to the band, and the line travels
 * **left** through it - the direction the native marquee had - so the text never reaches the
 * card's own edges. The band's share of the label's box is `debug.musiccover.scroll_band`
 * (0.3-1.0, default 0.62), so its width can be tried on the device without a rebuild.
 *
 * A line that fits its box is left exactly as the card laid it out: centred where the card centres
 * it, cut with an ellipsis, no band and no sweep. The same goes for a paused card (screen off,
 * always-on display): it gets the card's own presentation back.
 *
 * One instance per text view: the card keeps more than one copy of its labels (the one a card
 * holder reports and the one the lock screen actually draws), and [of] makes sure both ends point
 * at the same controller instead of two of them fighting over the same view.
 */
internal class MediaTextMarquee private constructor(val view: TextView, private val name: String) {
    private data class Original(
        val ellipsize: TextUtils.TruncateAt?,
        val selected: Boolean,
        val repeatLimit: Int,
        val horizontal: Boolean,
        val maxLines: Int,
        val maxHeight: Int,
        val maxWidth: Int,
        val paddingLeft: Int,
        val paddingRight: Int,
        val lpWidth: Int,
        val lpHeight: Int,
    )

    /** One controller per label, whichever copy of the card asked for it. */
    companion object {
        private val instances = WeakHashMap<TextView, MediaTextMarquee>()

        fun of(view: TextView, name: String): MediaTextMarquee =
            instances.getOrPut(view) { MediaTextMarquee(view, name) }

        @JvmStatic fun describeAll(): String = instances.values.joinToString("; ") { it.describe() }

        /** The band's default share of the label's box; symmetric insets of half of the rest. */
        private const val BAND = 0.62f
        /** How long the line rests at either end of a sweep. */
        private const val HOLD_MS = 1500L
        /** A sweep runs at about this many dp a second. */
        private const val SPEED_DP = 42f
        private const val MIN_SWEEP_MS = 1400L
        private const val MAX_SWEEP_MS = 9000L
        private const val PROP = "debug.musiccover.scroll_band"
    }

    private var original: Original? = null
    /**
     * The box the card gave the label before it was armed.
     *
     * A horizontally scrolling TextView asks its parent for the whole line's width, so left alone
     * it grows from the card's box to the line's width and the card centres *that* - which slides
     * the band off the card (2026-11-30: the label sat at x=-177 and the band hung over the card's
     * left edge). The box is therefore pinned as the view's max width while the sweep runs.
     */
    private var pinnedBox = 0
    private var sweeping = false
    private var clipped = false
    private val band = Rect()
    private val current = Rect()
    /** How far the line travels for its tail to reach the band's right edge. */
    private var travel = 0f
    private var sweepMs = 0L
    private var startedAt = 0L
    private var lastX = Int.MIN_VALUE
    private var lastText: String? = null
    private var bandReadAt = 0L
    private var bandRead: Float? = null
    /** What the last pass was told, for `op mediastate`. */
    private var lastEnabled = false
    private var lastAwake = false
    private var lastShown = false

    private val tick = object : Runnable {
        override fun run() {
            if (!sweeping) return
            applyFrame()
            view.postOnAnimation(this)
        }
    }

    fun update(enabled: Boolean, running: Boolean) {
        if (!enabled) {
            stop()
            restore()
            return
        }
        if (original == null) {
            original = Original(view.ellipsize, view.isSelected, view.marqueeRepeatLimit,
                view.isHorizontallyScrollable, view.maxLines, view.maxHeight, view.maxWidth,
                view.paddingLeft, view.paddingRight,
                view.layoutParams?.width ?: 0, view.layoutParams?.height ?: 0)
        }
        val saved = original ?: return
        if (!clipped && view.width > 0) {
            // The card's own measurements, taken while nothing is pinned: this is the box the
            // band has to sit in.
            pinnedBox = view.width - saved.paddingLeft - saved.paddingRight
        }
        val box = if (pinnedBox > 0) pinnedBox else view.width - saved.paddingLeft - saved.paddingRight
        if (box <= 0 || view.height <= 0) {
            stop()
            cardLayout(saved)
            return
        }
        val width = lineWidth()
        val bandWidth = (box * bandShare()).roundToInt().coerceAtLeast(1)
        if (width <= box || bandWidth >= box) {
            // Nothing to sweep: the card's own presentation (centred, ellipsised) wins.
            stop()
            cardLayout(saved)
            return
        }
        val text = view.text?.toString()
        if (text != lastText) {
            // A new line starts its sweep from the beginning rather than from wherever the old one
            // happened to be.
            lastText = text
            startedAt = 0L
            if (view.scrollX != 0) view.scrollTo(0, 0)
        }
        if (!running) {
            // Paused (screen off, always-on display): what the card itself would show.
            stop()
            cardLayout(saved)
            return
        }
        arm(box, bandWidth, width)
        if (!sweeping) start()
    }

    fun describe(): String {
        val clip = if (view.getClipBounds(current)) current.toShortString() else "none"
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        return "$name@${Integer.toHexString(System.identityHashCode(view))}" +
            " w=${view.width} h=${view.height} at=${at[0]},${at[1]}" +
            " lp=${view.layoutParams?.width}x${view.layoutParams?.height}" +
            " parent=${view.parent?.javaClass?.simpleName}" +
            " pad=${view.paddingLeft},${view.paddingRight} gravity=${view.gravity}" +
            " shown=${view.isShown} alpha=${view.alpha} ell=${view.ellipsize} sel=${view.isSelected}" +
            " box=${boxOf()} pin=$pinnedBox maxW=${view.maxWidth} line=${lineWidth().toInt()}" +
            " band=${band.width()}" +
            " sweep=$sweeping x=${view.scrollX} clip=$clip text=${view.text?.length ?: 0}" +
            " enabled=$lastEnabled awake=$lastAwake shownByUs=$lastShown why=${hiddenReason()}"
    }

    /** Why the label may not draw, for `op mediastate`. */
    private fun hiddenReason(): String {
        if (!view.isAttachedToWindow) return "detached"
        if (!view.isShown) return "not-shown visibility=${view.visibility}"
        if (view.windowVisibility != View.VISIBLE) return "window=${view.windowVisibility}"
        var current: View? = view.parent as? View
        while (current != null) {
            if (current.alpha <= .01f) return "ancestor ${current.javaClass.simpleName} alpha=${current.alpha}"
            current = current.parent as? View
        }
        return "visible"
    }

    /** Record what the last pass was told, so `op mediastate` can explain a quiet label. */
    fun note(enabled: Boolean, awake: Boolean, shown: Boolean) {
        lastEnabled = enabled
        lastAwake = awake
        lastShown = shown
    }

    private fun start() {
        sweeping = true
        if (startedAt == 0L) startedAt = SystemClock.uptimeMillis()
        lastX = Int.MIN_VALUE
        applyFrame()
        view.postOnAnimation(tick)
    }

    private fun stop() {
        if (sweeping) {
            sweeping = false
            view.removeCallbacks(tick)
        }
        if (clipped) {
            clipped = false
            view.clipBounds = null
        }
        if (view.scrollX != 0) view.scrollTo(0, 0)
        lastX = 0
    }

    /** Arm the band: symmetric paddings put the line's start at the band's left edge. */
    private fun arm(box: Int, bandWidth: Int, width: Float) {
        val inset = (box - bandWidth) / 2
        // Keep the card's box: an unwrapped line otherwise asks for its full width and the card
        // re-centres the grown label, which would carry the band off the card. `maxWidth` alone is
        // not enough - TextView clamps before the paddings, so the pinned layout width is what
        // really holds the box the card measured.
        if (pinnedBox > 0) {
            if (view.maxWidth != pinnedBox) view.maxWidth = pinnedBox
            val lp = view.layoutParams
            if (lp != null && lp.width != pinnedBox) {
                lp.width = pinnedBox
                view.layoutParams = lp
            }
        }
        if (view.paddingLeft != inset || view.paddingRight != inset) {
            view.setPadding(inset, view.paddingTop, inset, view.paddingBottom)
        }
        band.set(inset, 0, inset + bandWidth, view.height)
        clipped = true
        if (!view.getClipBounds(current) || current != band) view.clipBounds = band
        if (view.maxLines != 1) view.maxLines = 1
        if (!view.isHorizontallyScrollable) view.setHorizontallyScrolling(true)
        if (view.ellipsize != null) view.ellipsize = null
        if (view.isSelected) view.isSelected = false
        travel = (width - bandWidth).coerceAtLeast(1f)
        sweepMs = (travel / (SPEED_DP * view.resources.displayMetrics.density) * 1000f)
            .toLong().coerceIn(MIN_SWEEP_MS, MAX_SWEEP_MS)
    }

    /** 0 while the line rests at the start, 1 while it rests at the end. */
    private fun progress(): Float {
        if (sweepMs <= 0L) return 0f
        if (startedAt == 0L) startedAt = SystemClock.uptimeMillis()
        val cycle = sweepMs + HOLD_MS * 2
        val t = (SystemClock.uptimeMillis() - startedAt) % cycle
        return when {
            t < HOLD_MS -> 0f
            t < HOLD_MS + sweepMs -> (t - HOLD_MS).toFloat() / sweepMs
            else -> 1f
        }
    }

    private fun applyFrame() {
        val x = (travel * progress()).roundToInt()
        if (x != lastX) {
            lastX = x
            view.scrollTo(x, 0)
        }
    }

    /** The label's own content box as the card laid it out (paddings before the band). */
    private fun boxOf(): Int {
        if (pinnedBox > 0) return pinnedBox
        val saved = original ?: return view.width
        return view.width - saved.paddingLeft - saved.paddingRight
    }

    /**
     * The width the whole line wants, emoji included: what a sweep has to cover.
     *
     * Measured with the paint rather than read from the layout, because while the card still cuts
     * the line with an ellipsis its layout only reports the cut width - a line that looked like it
     * fitted would never be armed. Once armed the layout holds the whole line, so its own extent
     * is taken when that is the larger of the two.
     */
    private fun lineWidth(): Float {
        val text = view.text ?: return 0f
        if (text.isEmpty()) return 0f
        val measured = view.paint.measureText(text, 0, text.length)
        val layout = view.layout
        val laid = if (view.isHorizontallyScrollable && layout != null && layout.lineCount == 1)
            layout.getLineMax(0) else 0f
        return maxOf(measured, laid)
    }

    /** Give the label back the width the card's own layout asked for. */
    private fun unpin(saved: Original) {
        val lp = view.layoutParams
        if (lp != null && (lp.width != saved.lpWidth || lp.height != saved.lpHeight)) {
            lp.width = saved.lpWidth
            lp.height = saved.lpHeight
            view.layoutParams = lp
        }
        if (view.maxWidth != saved.maxWidth) view.maxWidth = saved.maxWidth
    }

    /** Put the card's own presentation back, but stay ready to sweep again. */
    private fun cardLayout(saved: Original) {
        if (view.paddingLeft != saved.paddingLeft || view.paddingRight != saved.paddingRight) {
            view.setPadding(saved.paddingLeft, view.paddingTop, saved.paddingRight, view.paddingBottom)
        }
        if (view.isSelected != saved.selected) view.isSelected = saved.selected
        if (view.ellipsize != saved.ellipsize) view.ellipsize = saved.ellipsize
        if (view.marqueeRepeatLimit != saved.repeatLimit) view.marqueeRepeatLimit = saved.repeatLimit
        if (view.isHorizontallyScrollable != saved.horizontal) view.setHorizontallyScrolling(saved.horizontal)
        unpin(saved)
        if (saved.maxLines >= 0) {
            if (view.maxLines != saved.maxLines) view.maxLines = saved.maxLines
        } else if (view.maxHeight != saved.maxHeight) {
            view.maxHeight = saved.maxHeight
        }
        if (view.scrollX != 0) view.scrollTo(0, 0)
    }

    fun restore() {
        val saved = original ?: return
        original = null
        sweeping = false
        clipped = false
        view.removeCallbacks(tick)
        view.clipBounds = null
        view.scrollTo(0, 0)
        if (view.paddingLeft != saved.paddingLeft || view.paddingRight != saved.paddingRight) {
            view.setPadding(saved.paddingLeft, view.paddingTop, saved.paddingRight, view.paddingBottom)
        }
        lastX = 0
        lastText = null
        startedAt = 0L
        view.isSelected = false
        view.ellipsize = saved.ellipsize
        view.marqueeRepeatLimit = saved.repeatLimit
        view.setHorizontallyScrolling(saved.horizontal)
        unpin(saved)
        if (saved.maxLines >= 0) view.maxLines = saved.maxLines
        else view.maxHeight = saved.maxHeight
        view.isSelected = saved.selected
    }

    /** The band's share of the label's box, from [PROP] when it holds a usable number. */
    private fun bandShare(): Float {
        val now = SystemClock.uptimeMillis()
        if (now - bandReadAt >= 1000L) {
            bandReadAt = now
            bandRead = runCatching {
                val props = Class.forName("android.os.SystemProperties")
                val raw = props.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, PROP, "") as? String
                raw?.toFloatOrNull()?.takeIf { it in 0.3f..1f }
            }.getOrNull()
        }
        return bandRead ?: BAND
    }
}
