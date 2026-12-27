package com.mimi.assistant.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.mimi.assistant.R
import com.mimi.assistant.data.VoiceState
import kotlin.math.abs
import kotlin.math.sin

/**
 * Animated up-and-down voice waveform bar for Mimi's bottom floating overlay and inline chat bar.
 */
class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 9
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val primaryColor = ContextCompat.getColor(context, R.color.mimi_primary)
    private val secondaryColor = ContextCompat.getColor(context, R.color.mimi_secondary)
    private val mutedColor = ContextCompat.getColor(context, R.color.mimi_text_muted)
    private val warningColor = ContextCompat.getColor(context, R.color.mimi_warning)

    private var phase = 0f
    private var rmsFactor = 0.25f
    private var mode: VoiceState = VoiceState.IDLE

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 950L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun setMode(voiceState: VoiceState) {
        mode = voiceState
        invalidate()
    }

    fun updateRms(rmsdB: Float) {
        // Android SpeechRecognizer typically delivers -2 .. +10 dB
        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.15f, 1.0f)
        rmsFactor = rmsFactor * 0.55f + normalized * 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slot = w / barCount
        val barWidth = (slot * 0.42f).coerceAtLeast(4f)
        val centerY = h / 2f
        val maxHalf = h * 0.44f
        val minHalf = h * 0.10f

        for (i in 0 until barCount) {
            val offset = i * 0.7f
            val wave = abs(sin(phase + offset))
            val amp = when (mode) {
                VoiceState.LISTENING -> minHalf + (maxHalf - minHalf) * (wave * rmsFactor).coerceIn(0.1f, 1f)
                VoiceState.SPEAKING -> minHalf + (maxHalf - minHalf) * (0.35f + 0.65f * wave)
                VoiceState.THINKING -> minHalf + (maxHalf - minHalf) * (0.18f + 0.45f * wave)
                VoiceState.IDLE -> minHalf + (maxHalf - minHalf) * (0.08f + 0.12f * wave)
            }

            barPaint.color = when (mode) {
                VoiceState.LISTENING -> if (i % 2 == 0) secondaryColor else primaryColor
                VoiceState.SPEAKING -> if (i % 2 == 0) primaryColor else secondaryColor
                VoiceState.THINKING -> warningColor
                VoiceState.IDLE -> mutedColor
            }

            val cx = slot * i + slot / 2f
            barRect.set(cx - barWidth / 2f, centerY - amp, cx + barWidth / 2f, centerY + amp)
            canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
        }
    }
}
