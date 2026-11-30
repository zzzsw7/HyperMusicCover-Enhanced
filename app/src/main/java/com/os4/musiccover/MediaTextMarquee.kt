package com.os4.musiccover

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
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
 * The card's two song lines, drawn by the module: centred while they fit, swept through the
 * label's box while they do not.
 *
 * ## Why the module draws them
 *
 * Two separate problems, both measured on the phone (2026-11-30):
 *
 * 1. `TextView.setEllipsize(MARQUEE)` lays an over-long line out from the view's own left edge, so
 *    arming it dragged the card's centred title off centre the moment the screen came on - while
 *    the always-on display, where the marquee is paused, still had it centred (user: "the song
 *    name is not centred with scrolling song info on, screen on").
 * 2. The OEM media header moves its own text in a single frame when the cover takes over from the
 *    spatial wallpaper - measured translation 8.8 -> 262 with no intermediate frame - and that
 *    translation is *its* to write: driving it from a pre-draw pass did not survive the frame, so
 *    the lines jumped from the left of the card to its middle (user, twice: "it jumps").
 *
 * So the lines are painted here instead. The label keeps its box, centring and layout untouched;
 * its own text is made transparent and this drawable paints the same line at
 *
 *     laid-out position - view.translationX
 *
 * which is the position the card's *layout* gives it. The OEM's translations move the view; taking
 * that translation back out means our line simply does not follow them, so there is nothing left
 * to jump. A line that fits is centred in the box; a longer one sweeps left through the box (the
 * direction the native marquee had), at 42dp/s, resting 1.5s at either end.
 *
 * `debug.musiccover.scroll_band` (0.3-1.0, default 1.0) narrows the sweep window: 1.0 is the whole
 * box, which is what the paused card shows, so the visible range matches the screen-off one.
 *
 * One controller per text view: the card keeps more than one copy of its labels (the one a holder
 * reports and the one the header draws), and [of] makes both point at the same controller.
 */
internal class MediaTextMarquee private constructor(val view: TextView, private val name: String) {
    /** One controller per label, whichever copy of the card asked for it. */
    companion object {
        private val instances = WeakHashMap<TextView, MediaTextMarquee>()

        fun of(view: TextView, name: String): MediaTextMarquee =
            instances.getOrPut(view) { MediaTextMarquee(view, name) }

        @JvmStatic fun describeAll(): String = instances.values.joinToString("; ") { it.describe() }

        /** The sweep window's share of the label's box; 1 = the whole box. */
        private const val BAND = 1f
        /** How long the line rests at either end of a sweep. */
        private const val HOLD_MS = 1500L
        /** A sweep runs at about this many dp a second. */
        private const val SPEED_DP = 42f
        private const val MIN_SWEEP_MS = 1400L
        private const val MAX_SWEEP_MS = 9000L
        private const val PROP = "debug.musiccover.scroll_band"
        /** A translation that changed this much between two frames was a jump, not an animation. */
        private const val JUMP_PX = 80f
    }

    private val band = Rect()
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
    /** How much of the card's translation has been cancelled to absorb a jump, and its state. */
    private var cancelled = 0f
    private var lastTranslation = 0f
    private var lastDrawnAt = 0L

    private val line = object : Drawable() {
        override fun draw(canvas: Canvas) {
            val text = view.text ?: return
            if (text.isEmpty()) return
            val box = boxWidth()
            if (box <= 0 || view.height <= 0) return
            val baseline = baseline()
            if (baseline <= 0f) return
            val textPaint = paint ?: TextPaint(view.paint).also {
                it.textAlign = Paint.Align.LEFT
                paint = it
            }
            textPaint.color = drawColor
            val width = textPaint.measureText(text, 0, text.length)
            val now = SystemClock.uptimeMillis()
            val translation = view.translationX
            // A translation the card changes by a jump rather than by animating is the one thing
            // that has to be taken back out: measured 8.8 -> 262 in a single frame when the cover
            // took over, which the user saw as the lines jumping from the left to the middle.
            // Whatever it animates is followed as it is, so the entry of the card looks exactly
            // like the card's own text and nothing can jump at the hand-over (2026-11-30).
            if (now - lastDrawnAt <= 50L && kotlin.math.abs(translation - lastTranslation) >= JUMP_PX) {
                cancelled += translation - lastTranslation
            }
            lastTranslation = translation
            lastDrawnAt = now
            // The card's own position for this line, with any jump it made taken back out.
            val apply = translation - cancelled
            val x: Float
            if (width <= box) {
                x = view.paddingLeft + (box - width) / 2f + apply
            } else {
                x = band.left - offset() + apply
            }
            canvas.save()
            canvas.clipRect(
                view.paddingLeft.toFloat(), 0f,
                (view.paddingLeft + box).toFloat(), view.height.toFloat()
            )
            canvas.drawText(text, 0, text.length, x, baseline, textPaint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    fun update(enabled: Boolean, running: Boolean) {
        val box = boxWidth()
        val width = if (box > 0) lineWidth() else 0f
        val bandWidth = if (box > 0) (box * bandShare()).roundToInt().coerceIn(1, box) else 0
        val state = when {
            !enabled -> "off"
            box <= 0 || view.height <= 0 -> "not-laid-out"
            !running -> "paused"
            width <= box -> "centred"
            bandWidth <= 0 -> "no-band"
            else -> "sweep"
        }
        if (state == "off" || state == "not-laid-out" || state == "paused") {
            // The card's own line again, wherever it puts it.
            stop()
        } else {
            val text = view.text?.toString()
            if (text != lastText) {
                lastText = text
                startedAt = 0L
                // A new line starts where the card puts it, not where the last one was held.
                cancelled = 0f
                lastDrawnAt = 0L
            }
            arm(box, bandWidth, width)
            start()
        }
        // `op scrolllabels` gives a snapshot; this gives the order things happened in, which is
        // what a transition that flickers between two looks has to be read on.
        if (state != lastState) {
            lastState = state
            if (state == "off" || state == "paused" || state == "not-laid-out") {
                // The card draws its own line again: forget the jump we were holding off, so the
                // next takeover starts exactly where the card has it.
                cancelled = 0f
                lastDrawnAt = 0L
            }
            Xp.log("MCScroll: $name@${Integer.toHexString(System.identityHashCode(view))} -> $state"
                + " (enabled=$enabled running=$running box=$box line=${width.toInt()}"
                + " band=$bandWidth tx=${view.translationX})")
        }
    }

    fun describe(): String {
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        return "$name@${Integer.toHexString(System.identityHashCode(view))}" +
            " w=${view.width} h=${view.height} at=${at[0]},${at[1]} tx=${view.translationX}" +
            " pad=${view.paddingLeft},${view.paddingRight}" +
            " shown=${view.isShown} alpha=${view.alpha} color=${Integer.toHexString(view.currentTextColor)}" +
            " box=${boxWidth()} line=${lineWidth().toInt()} band=$band draw=$overlayAdded" +
            " offset=${offset().toInt()} ms=$sweepMs" +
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
        line.invalidateSelf()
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
                line.invalidateSelf()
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
        // colour the card applies (a theme change) becomes the drawn colour on the next pass.
        if (view.currentTextColor != Color.TRANSPARENT) {
            originalColor = view.currentTextColor
            drawColor = view.currentTextColor
            view.setTextColor(Color.TRANSPARENT)
        }
        if (!overlayAdded) {
            line.setBounds(0, 0, view.width, view.height)
            view.overlay.add(line)
            overlayAdded = true
            line.invalidateSelf()
        }
    }

    private fun stop() {
        if (!overlayAdded) return
        ticking = false
        view.removeCallbacks(tick)
        view.overlay.remove(line)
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
        lastState = null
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

    private fun boxWidth(): Int = view.width - view.paddingLeft - view.paddingRight

    /**
     * The width the whole line wants, emoji included.
     *
     * Measured with the paint rather than read from the layout: the card cuts the line with an
     * ellipsis, so its layout only reports the cut width and a line that overflowed would look
     * like it fitted.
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
