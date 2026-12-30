package com.mimi.assistant.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.mimi.assistant.R
import com.mimi.assistant.data.VoiceState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Glowing cyan-to-pink curved voice wave used by the bottom floating overlay,
 * expanded capsule and inline chat bar.
 */
class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val cyan = ContextCompat.getColor(context, R.color.mimi_primary)
    private val pink = ContextCompat.getColor(context, R.color.mimi_secondary)
    private val muted = ContextCompat.getColor(context, R.color.mimi_text_muted)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val glowPath = Path()

    private var phase = 0f
    private var rmsFactor = 0.25f
    private var mode: VoiceState = VoiceState.IDLE
    private var gradientReady = false

    private val animator = ValueAnimator.ofFloat(0f, (PI * 2.0).toFloat()).apply {
        duration = 1400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            if (isAttachedToWindow) invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            val shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(cyan, pink, pink, cyan),
                floatArrayOf(0f, 0.4f, 0.7f, 1f),
                Shader.TileMode.CLAMP
            )
            corePaint.shader = shader
            glowPaint.shader = shader
            gradientReady = true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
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

        val centerY = h / 2f
        val maxAmp = h * 0.34f
        val baseAmp = when (mode) {
            VoiceState.LISTENING -> maxAmp * (0.35f + 0.65f * rmsFactor)
            VoiceState.SPEAKING -> maxAmp * 0.85f
            VoiceState.THINKING -> maxAmp * 0.35f
            VoiceState.IDLE -> maxAmp * 0.16f
        }

        val steps = 48
        path.reset()
        glowPath.reset()
        for (i in 0..steps) {
            val x = w * i / steps
            val t = i.toFloat() / steps
            val envelope = sin(t * PI).toFloat().coerceAtLeast(0.12f)
            val wave = sin(phase + t * PI.toFloat() * 3.2f) * 0.65f +
                sin(phase * 1.7f + t * PI.toFloat() * 6.4f) * 0.35f
            val y = centerY + wave * baseAmp * envelope * abs(wave).coerceAtLeast(0.35f)
            if (i == 0) {
                path.moveTo(x, y)
                glowPath.moveTo(x, y)
            } else {
                path.lineTo(x, y)
                glowPath.lineTo(x, y)
            }
        }

        if (!gradientReady) {
            corePaint.color = if (mode == VoiceState.IDLE) muted else cyan
            glowPaint.color = corePaint.color
        }
        val alphaScale = if (mode == VoiceState.IDLE) 130 else 255

        glowPaint.strokeWidth = h * 0.36f
        glowPaint.alpha = (alphaScale * 0.28f).toInt()
        canvas.drawPath(glowPath, glowPaint)

        glowPaint.strokeWidth = h * 0.22f
        glowPaint.alpha = (alphaScale * 0.42f).toInt()
        canvas.drawPath(glowPath, glowPaint)

        corePaint.strokeWidth = (h * 0.075f).coerceIn(2f, 5f)
        corePaint.alpha = alphaScale
        canvas.drawPath(path, corePaint)
    }
}
