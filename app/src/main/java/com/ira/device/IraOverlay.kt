package com.ira.device

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import kotlin.math.sin

/**
 * IRA over any app, like Siri: a small panel at the bottom of the screen with a glowing orb and
 * what IRA heard or says. Shown when "IRA" is heard while the app isn't on screen; a tap dismisses
 * it and stops IRA talking. It never takes the keyboard or covers more than its own strip.
 *
 * Android needs a reason to let an app draw over others: IRA's accessibility helper (if the owner
 * turned it on) or "display over other apps". With neither, IRA just answers by voice.
 */
object IraOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var view: Panel? = null
    private var manager: WindowManager? = null
    @Volatile var visible = false; private set

    fun available(context: Context): Boolean = WhatsAppSender.service() != null || Settings.canDrawOverlays(context)

    fun show(context: Context, state: CoreState, text: String) = main.post {
        val existing = view
        if (existing != null) { existing.set(state, text); return@post }
        val helper = WhatsAppSender.service()
        val host: Context = helper ?: context.applicationContext
        val type = when {
            helper != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(context) -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return@post
        }
        val density = host.resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, (132 * density).toInt(), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM; y = (56 * density).toInt() }
        val panel = Panel(host).apply {
            set(state, text)
            setOnClickListener { Speaker.stop(); HandsFree.followUpEnds.set(0); HandsFree.pendingConfirm = null; hide() }
        }
        runCatching {
            val wm = host.getSystemService(WindowManager::class.java)
            wm.addView(panel, params)
            manager = wm; view = panel; visible = true
        }.onFailure { Log.w("IRA-overlay", "could not show the overlay", it) }
    }

    fun level(level: Float) { view?.level = level }

    fun hide() = main.post {
        val panel = view ?: return@post
        runCatching { manager?.removeView(panel) }
        view = null; manager = null; visible = false
    }

    /** The panel: a dark rounded strip, IRA's orb on the left, up to three lines of text. */
    private class Panel(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 4, 8, 14) }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * d }
        private val orb = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * d }
        private val words = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 17f * d; color = Color.WHITE }
        private var layout: StaticLayout? = null
        private var text = ""
        private var color = Color.CYAN
        private val born = System.nanoTime()
        @Volatile var level = 0f
        private var smooth = 0f

        fun set(state: CoreState, newText: String) {
            color = CorePalette.of(state).toArgb()
            if (newText != text) { text = newText; layout = null }
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { layout = null }

        override fun onDraw(canvas: Canvas) {
            val t = (System.nanoTime() - born) / 1e9f
            val pad = 12 * d
            val radius = 28 * d
            canvas.drawRoundRect(pad, 0f, width - pad, height.toFloat() - 2 * d, radius, radius, background)
            border.color = color and 0x00FFFFFF or (0x99 shl 24)
            canvas.drawRoundRect(pad, 0f, width - pad, height.toFloat() - 2 * d, radius, radius, border)

            // the orb: breathes by itself and swells with the sound level
            smooth += (level - smooth) * 0.25f
            val cx = pad + 58 * d
            val cy = height / 2f
            val r = (24 + 3 * sin(t * 2.4f) + 14 * smooth) * d
            orb.shader = RadialGradient(cx, cy, r * 1.5f, intArrayOf(Color.WHITE, color, color and 0x00FFFFFF),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r * 1.5f, orb)
            ring.color = color and 0x00FFFFFF or (0xAA shl 24)
            canvas.drawCircle(cx, cy, r + 9 * d + 3 * d * sin(t * 1.3f), ring)

            val left = (pad + 112 * d).toInt()
            val room = (width - left - pad - 16 * d).toInt().coerceAtLeast(1)
            val block = layout ?: StaticLayout.Builder.obtain(text, 0, text.length, words, room)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(2 * d, 1f).build().also { layout = it }
            canvas.save()
            canvas.translate(left.toFloat(), (height - block.height) / 2f)
            block.draw(canvas)
            canvas.restore()
            postInvalidateOnAnimation()
        }
    }
}
