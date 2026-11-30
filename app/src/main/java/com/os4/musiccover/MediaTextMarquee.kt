package com.os4.musiccover

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.TextPaint
import android.view.View
import android.widget.TextView
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * A song label whose line sweeps inside its own box - or inside a narrower band in the middle of
 * it, if `debug.musiccover.scroll_band` asks for one.
 *
 * ## Why it is drawn, not scrolled
 *
 * `TextView.setEllipsize(MARQUEE)` lays an over-long line out from the view's own left edge, so
 * arming it dragged the card's centred title off centre the moment the screen came on, while the
 * always-on display - where the marquee is paused - still had it centred (user, 2026-11-30: "the
 * song name is not centred with scrolling song info on, screen on").
 *
 * Driving the TextView itself does not work either (2026-11-30, measured): a horizontally
 * scrolling TextView asks its parent for the whole line's width, so the card re-measures and
 * re-centres the label - pinning `maxWidth` and the layout width kept the view at 679px but the
 * parent still laid it out where the grown label would have gone (x=-150 instead of x=296), which
 * put the band over the card's left edge. The label is therefore **left exactly as the card laid
 * it out** and the sweeping line is painted on top of it: a drawable in the view's overlay clips
 * to the band and draws the whole line at the sweep's offset, while the view's own text is made
 * transparent for the duration.
 *
 * The window is the label's whole box by default, so the range text is seen in matches the paused
 * card (user, 2026-11-30: "the visible range with the screen on should be as wide as with the
 * screen off"); the line travels **left** through it - the direction the native marquee had - and
 * its start sits at the window's left edge, so nothing ever reaches the card's own edges. A line
 * that fits its box, and a paused card (screen off, always-on display), keep the card's own
 * centred, ellipsised presentation.
 *
 * One instance per text view: the card keeps more than one copy of its labels (the one a holder
 * reports and the one the header draws), and [of] makes both point at the same controller.
 */
internal class MediaTextMarquee private constructor(val view: TextView, private val name: String) {
    /** One controller per label, whichever copy of the card asked for it. */
    companion object {
        private val instances = WeakHashMap<TextView, MediaTextMarquee>()

        fun of(view: TextView, name: String): MediaTextMarquee =
            instances.getOrPut(view) { MediaTextMarquee(view, name) }

        @JvmStatic fun describeAll(): String = instances.values.joinToString("; ") { it.describe() }

        /**
         * The band's share of the label's box: 1 = the whole box, which is what the card itself
         * uses for the centred, ellipsised line while the screen is off (user, 2026-11-30: "the
         * visible range with the screen on should be as wide as it is with the screen off").
         * Lower it with `debug.musiccover.scroll_band` to narrow the window again.
         */
        private const val BAND = 1f
        /** How long the line rests at either end of a sweep. */
        private const val HOLD_MS = 1500L
        /** A sweep runs at about this many dp a second. */
        private const val SPEED_DP = 42f
        private const val MIN_SWEEP_MS = 1400L
        private const val MAX_SWEEP_MS = 9000L
        private const val PROP = "debug.musiccover.scroll_band"
        /** How quickly the drawn line's own position is followed (first-order low-pass). */
        private const val FOLLOW_TAU = 0.06f
    }

    private val band = Rect()
    private val bounds = Rect()
    /** The colour the label had before it was made transparent, and what the sweep paints with. */
    private var drawColor = Color.WHITE
    private var originalColor: Int? = null
    private var overlayAdded = false
    private var ticking = false
    private var paint: TextPaint? = null
    private var travel = 0f
    private var sweepMs = 0L
    private var startedAt = 0L
    private var lastOffset = -1f
    private var lastText: String? = null
    private var bandReadAt = 0L
    private var bandRead: Float? = null
    /** What the last pass was told, for `op scrolllabels`. */
    private var lastEnabled = false
    private var lastAwake = false
    private var lastShown = false
    private var lastState: String? = null

    private val sweep = object : Drawable() {
        override fun draw(canvas: Canvas) {
            val text = view.text ?: return
            if (text.isEmpty() || band.isEmpty) return
            val baseline = baseline()
            if (baseline <= 0f) return
            val textPaint = paint ?: TextPaint(view.paint).also {
                it.textAlign = android.graphics.Paint.Align.LEFT
                paint = it
            }
            textPaint.color = drawColor
            canvas.save()
            canvas.clipRect(band)
            canvas.drawText(text, 0, text.length, (band.left - offset()).toFloat(), baseline, textPaint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    fun update(enabled: Boolean, running: Boolean) {
        val box = view.width - view.paddingLeft - view.paddingRight
        val width = if (box > 0) lineWidth() else 0f
        val bandWidth = if (box > 0) (box * bandShare()).roundToInt().coerceIn(1, box) else 0
        val state = when {
            !enabled -> "off"
            box <= 0 || view.height <= 0 -> "not-laid-out"
            !running -> "paused"
            width <= box -> "fits"
            bandWidth <= 0 -> "no-band"
            else -> "sweep"
        }
        if (state != "sweep") {
            // Nothing to sweep, a paused card, or the switch off: the card's own centred,
            // ellipsised line wins.
            stop()
        } else {
            val text = view.text?.toString()
            if (text != lastText) {
                lastText = text
                startedAt = 0L
            }
            arm(box, bandWidth, width)
            start()
        }
        // `op scrolllabels` gives a snapshot; this gives the order things happened in, which is
        // what a transition that flickers between two looks has to be read on (2026-11-30).
        if (state != lastState) {
            lastState = state
            Xp.log("MCScroll: $name@${Integer.toHexString(System.identityHashCode(view))} -> $state"
                + " (enabled=$enabled running=$running box=$box line=${width.toInt()}"
                + " band=$bandWidth w=${view.width} x=${view.translationX})")
        }
        // The card moves these two lines itself when the cover takes over, and it does it in one
        // pass (measured: translation 9 -> 262 while the box went 293 -> 546). Those are not the
        // views `Main.alignCardTextLeft` drives, so its smoothing never sees them. The labels the
        // card DRAWS are therefore followed here: where the line lands is low-passed over ~60ms,
        // and the translation handed to the view is whatever keeps it on that path - so a snap
        // becomes a ~150ms slide, and a motion the card is already animating only lags a little
        // (2026-11-30).
        if (enabled) followPlacement()
    }

    private var smoothedAt = 0L
    private var smoothedVisible = 0f
    private var applied = 0f

    private fun followPlacement() {
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        val now = SystemClock.uptimeMillis()
        val current = view.translationX
        // The translation the card asked for, with our own share taken back out.
        val cardTranslation = current - applied
        val boxLeft = at[0] - cardTranslation - applied
        val target = boxLeft + cardTranslation
        val dt = ((now - smoothedAt).coerceIn(0L, 120L)) / 1000f
        smoothedAt = now
        if (dt <= 0f) {
            smoothedVisible = target
        } else {
            val alpha = 1f - kotlin.math.exp(-dt / FOLLOW_TAU)
            smoothedVisible += (target - smoothedVisible) * alpha
            if (kotlin.math.abs(target - smoothedVisible) < 0.5f) smoothedVisible = target
        }
        val want = smoothedVisible - boxLeft
        applied = want - cardTranslation
        // One pixel is the resolution of the position being read; chasing it would redraw forever.
        if (kotlin.math.abs(current - want) >= 1f) view.translationX = want
        // Whether that write survives to the next frame is the question this answers: if the OEM
        // writes translationX again after us, the glide is invisible and the text still jumps.
        if (kotlin.math.abs(want - lastWant) >= 20f || kotlin.math.abs(current - lastWant) >= 20f) {
            if (kotlin.math.abs(cardTranslation - lastCardTx) >= 20f || kotlin.math.abs(current - lastWant) >= 20f) {
                Xp.log("MCFollow: $name card=$cardTranslation want=$want now=$current"
                    + " target=$target smoothed=$smoothedVisible dt=$dt")
            }
        }
        lastWant = want
        lastCardTx = cardTranslation
    }

    private var lastWant = 0f
    private var lastCardTx = 0f

    fun describe(): String {
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        return "$name@${Integer.toHexString(System.identityHashCode(view))}" +
            " w=${view.width} h=${view.height} at=${at[0]},${at[1]} pad=${view.paddingLeft},${view.paddingRight}" +
            " shown=${view.isShown} alpha=${view.alpha} color=${Integer.toHexString(view.currentTextColor)}" +
            " box=${view.width - view.paddingLeft - view.paddingRight} line=${lineWidth().toInt()}" +
            " band=$band draw=$overlayAdded offset=${offset().toInt()} ms=$sweepMs" +
            " enabled=$lastEnabled awake=$lastAwake shownByUs=$lastShown why=${hiddenReason()}"
    }

    /** Why the label may not draw, for `op scrolllabels`. */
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

    /** Record what the last pass was told, so `op scrolllabels` can explain a quiet label. */
    fun note(enabled: Boolean, awake: Boolean, shown: Boolean) {
        lastEnabled = enabled
        lastAwake = awake
        lastShown = shown
    }

    private fun start() {
        if (startedAt == 0L) startedAt = SystemClock.uptimeMillis()
        lastOffset = -1f
        sweep.invalidateSelf()
        if (ticking) return
        ticking = true
        view.postOnAnimation(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!overlayAdded) {
                ticking = false
                return
            }
            // Only a moved line is worth a frame: the rests at either end of a sweep would
            // otherwise redraw the whole lock screen for nothing.
            val offset = offset()
            if (offset != lastOffset) {
                lastOffset = offset
                sweep.invalidateSelf()
            }
            view.postOnAnimation(this)
        }
    }

    private fun arm(box: Int, bandWidth: Int, width: Float) {
        val inset = (box - bandWidth) / 2
        band.set(view.paddingLeft + inset, 0, view.paddingLeft + inset + bandWidth, view.height)
        travel = (width - bandWidth).coerceAtLeast(1f)
        sweepMs = (travel / (SPEED_DP * view.resources.displayMetrics.density) * 1000f)
            .toLong().coerceIn(MIN_SWEEP_MS, MAX_SWEEP_MS)
        paint?.let { if (it.textSize != view.textSize) it.textSize = view.textSize }
        // The view's own line is hidden while ours is drawn: its colour is remembered, and any new
        // colour the card applies (a theme change) becomes the sweep's colour on the next pass.
        if (view.currentTextColor != Color.TRANSPARENT) {
            originalColor = view.currentTextColor
            drawColor = view.currentTextColor
            view.setTextColor(Color.TRANSPARENT)
        }
        if (!overlayAdded) {
            bounds.set(0, 0, view.width, view.height)
            sweep.setBounds(bounds)
            view.overlay.add(sweep)
            overlayAdded = true
            sweep.invalidateSelf()
        }
    }

    private fun stop() {
        if (!overlayAdded) return
        ticking = false
        view.removeCallbacks(tick)
        view.overlay.remove(sweep)
        overlayAdded = false
        originalColor?.let { color ->
            if (view.currentTextColor == Color.TRANSPARENT) view.setTextColor(color)
        }
        originalColor = null
        startedAt = 0L
    }

    /** Drop the sweep for good: the card that owns the label is going away. */
    fun restore() {
        stop()
        lastText = null
        lastEnabled = false
        lastAwake = false
        lastShown = false
    }

    /** How far along the line the sweep is, in pixels from its start. */
    private fun offset(): Float {
        if (sweepMs <= 0L) return 0f
        if (startedAt == 0L) startedAt = SystemClock.uptimeMillis()
        val cycle = sweepMs + HOLD_MS * 2
        val t = (SystemClock.uptimeMillis() - startedAt) % cycle
        val fraction = when {
            t < HOLD_MS -> 0f
            t < HOLD_MS + sweepMs -> (t - HOLD_MS).toFloat() / sweepMs
            else -> 1f
        }
        return travel * fraction
    }

    /** Where the line's first glyph sits vertically, in the view's coordinates. */
    private fun baseline(): Float {
        val base = view.baseline
        if (base > 0) return base.toFloat()
        val layout = view.layout
        if (layout != null && layout.lineCount > 0) return (view.totalPaddingTop + layout.getLineBaseline(0)).toFloat()
        return view.totalPaddingTop + view.textSize
    }

    /**
     * The width the whole line wants, emoji included: what a sweep has to cover.
     *
     * Measured with the paint rather than read from the layout, because the card cuts the line
     * with an ellipsis and its layout only reports the cut width - a line that looked like it
     * fitted would never be armed.
     */
    private fun lineWidth(): Float {
        val text = view.text ?: return 0f
        if (text.isEmpty()) return 0f
        return view.paint.measureText(text, 0, text.length)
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
