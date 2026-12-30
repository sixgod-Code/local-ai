package com.sixgod.localai.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class OrbState {
    IDLE,
    LISTENING,
    TRANSCRIBING,
    THINKING,
    SPEAKING,
    ERROR
}

/**
 * 60fps Grokbot-inspired expressive cyber-bot mascot visualizer with animated LED eyes
 * and radial audio-reactive soundwave equalizer ring.
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var state: OrbState = OrbState.IDLE
    private var targetLevel: Float = 0f
    private var smoothLevel: Float = 0f
    private var phase: Float = 0f

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#070B14")
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val eyeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()
    private val headRect = RectF()
    private val visorRect = RectF()
    private val eyeRect = RectF()
    private val mouthPath = Path()

    fun setOrbState(newState: OrbState) {
        state = newState
        if (newState == OrbState.IDLE || newState == OrbState.ERROR) targetLevel = 0f
        postInvalidateOnAnimation()
    }

    fun setAudioLevel(level: Float) {
        targetLevel = level.coerceIn(0f, 1f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val baseR = min(width, height) * 0.25f
        if (baseR <= 4f) return

        phase += when (state) {
            OrbState.THINKING -> 0.085f
            OrbState.SPEAKING -> 0.075f
            OrbState.TRANSCRIBING -> 0.065f
            OrbState.LISTENING -> 0.048f
            else -> 0.028f
        }
        smoothLevel = smoothLevel * 0.78f + targetLevel * 0.22f

        val (primaryColor, secondaryColor) = when (state) {
            OrbState.IDLE -> Color.parseColor("#38BDF8") to Color.parseColor("#6366F1")
            OrbState.LISTENING -> Color.parseColor("#34D399") to Color.parseColor("#22D3EE")
            OrbState.TRANSCRIBING -> Color.parseColor("#FBBF24") to Color.parseColor("#38BDF8")
            OrbState.THINKING -> Color.parseColor("#818CF8") to Color.parseColor("#38BDF8")
            OrbState.SPEAKING -> Color.parseColor("#22D3EE") to Color.parseColor("#38BDF8")
            OrbState.ERROR -> Color.parseColor("#FB7185") to Color.parseColor("#BE123C")
        }

        val breath = sin(phase).toFloat() * 0.035f
        val bobY = sin(phase * 0.9f).toFloat() * (baseR * 0.045f)
        val audioScale = smoothLevel * 0.14f
        val coreR = baseR * (1f + breath + audioScale)
        val botCy = cy + bobY

        // 1. Ambient cyber halo
        val haloR = coreR * 2.0f
        glowPaint.shader = RadialGradient(
            cx, botCy, haloR,
            intArrayOf(
                Color.argb(90, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor)),
                Color.argb(28, Color.red(secondaryColor), Color.green(secondaryColor), Color.blue(secondaryColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.25f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, botCy, haloR, glowPaint)

        // 2. Rotating orbital rings
        val orbitR = baseR * 1.46f + smoothLevel * baseR * 0.16f
        arcRect.set(cx - orbitR, botCy - orbitR, cx + orbitR, botCy + orbitR)
        ringPaint.strokeWidth = 4f
        ringPaint.color = Color.argb(160, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor))
        val deg = (phase * 57.3f) % 360f
        canvas.drawArc(arcRect, deg, if (state == OrbState.THINKING) 115f else 75f, false, ringPaint)
        ringPaint.color = Color.argb(110, Color.red(secondaryColor), Color.green(secondaryColor), Color.blue(secondaryColor))
        canvas.drawArc(arcRect, deg + 180f, 80f, false, ringPaint)

        // 3. Radial soundwave equalizer bars (28 bars)
        val barCount = 28
        barPaint.strokeWidth = 4.5f
        val barInnerR = coreR * 1.15f
        for (i in 0 until barCount) {
            val angle = (2.0 * PI * i / barCount) + phase * 0.3
            val wave = (sin(angle * 3 + phase * 2.2) * 0.5 + 0.5).toFloat()
            val barAmp = when (state) {
                OrbState.LISTENING, OrbState.SPEAKING -> (0.05f + smoothLevel * 0.36f * (0.4f + wave * 0.8f))
                OrbState.THINKING, OrbState.TRANSCRIBING -> (0.07f + wave * 0.13f)
                else -> (0.03f + wave * 0.035f)
            }
            val barOuterR = barInnerR + baseR * barAmp
            val alpha = (105 + (barAmp * 320).toInt()).coerceIn(85, 235)
            barPaint.color = Color.argb(
                alpha,
                Color.red(if (i % 2 == 0) primaryColor else secondaryColor),
                Color.green(if (i % 2 == 0) primaryColor else secondaryColor),
                Color.blue(if (i % 2 == 0) primaryColor else secondaryColor)
            )
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            canvas.drawLine(
                cx + cosA * barInnerR,
                botCy + sinA * barInnerR,
                cx + cosA * barOuterR,
                botCy + sinA * barOuterR,
                barPaint
            )
        }

        // 4. Cute Grokbot antennas
        val antPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#64748B")
            strokeWidth = coreR * 0.11f
            strokeCap = Paint.Cap.ROUND
        }
        val leftTipX = cx - coreR * 0.62f
        val rightTipX = cx + coreR * 0.62f
        val tipY = botCy - coreR * 1.02f
        canvas.drawLine(cx - coreR * 0.42f, botCy - coreR * 0.72f, leftTipX, tipY, antPaint)
        canvas.drawLine(cx + coreR * 0.42f, botCy - coreR * 0.72f, rightTipX, tipY, antPaint)
        eyeFillPaint.color = primaryColor
        canvas.drawCircle(leftTipX, tipY, coreR * 0.07f, eyeFillPaint)
        canvas.drawCircle(rightTipX, tipY, coreR * 0.07f, eyeFillPaint)

        // 5. Metallic rounded robot head shell
        val headW = coreR * 1.92f
        val headH = coreR * 1.56f
        headRect.set(cx - headW / 2f, botCy - headH / 2f, cx + headW / 2f, botCy + headH / 2f)
        headPaint.shader = RadialGradient(
            cx - headW * 0.18f, botCy - headH * 0.3f, headW * 0.9f,
            intArrayOf(Color.parseColor("#475569"), Color.parseColor("#1E293B"), Color.parseColor("#0F172A")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(headRect, headH * 0.42f, headH * 0.42f, headPaint)
        rimPaint.color = Color.argb(170, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor))
        canvas.drawRoundRect(headRect, headH * 0.42f, headH * 0.42f, rimPaint)

        // 6. Glossy dark obsidian visor screen
        val visorW = headW * 0.76f
        val visorH = headH * 0.66f
        visorRect.set(cx - visorW / 2f, botCy - visorH / 2f, cx + visorW / 2f, botCy + visorH / 2f)
        canvas.drawRoundRect(visorRect, visorH * 0.34f, visorH * 0.34f, visorPaint)

        // 7. Expressive glowing cyan LED eyes based on OrbState
        val eyeOffsetX = visorW * 0.22f
        val eyeY = botCy - visorH * 0.03f
        val eyeR = visorW * 0.13f
        eyePaint.color = primaryColor
        eyePaint.strokeWidth = (coreR * 0.095f).coerceAtLeast(6f)
        eyeFillPaint.color = primaryColor

        // Occasional natural blink in IDLE
        val blinkCycle = (phase % 12f)
        val isBlinking = state == OrbState.IDLE && blinkCycle > 11.55f

        when (state) {
            OrbState.IDLE -> {
                if (isBlinking) {
                    canvas.drawLine(cx - eyeOffsetX - eyeR, eyeY, cx - eyeOffsetX + eyeR, eyeY, eyePaint)
                    canvas.drawLine(cx + eyeOffsetX - eyeR, eyeY, cx + eyeOffsetX + eyeR, eyeY, eyePaint)
                } else {
                    // Happy cute curved eyes ^_^
                    eyeRect.set(cx - eyeOffsetX - eyeR, eyeY - eyeR * 0.55f, cx - eyeOffsetX + eyeR, eyeY + eyeR * 0.95f)
                    canvas.drawArc(eyeRect, 195f, 150f, false, eyePaint)
                    eyeRect.set(cx + eyeOffsetX - eyeR, eyeY - eyeR * 0.55f, cx + eyeOffsetX + eyeR, eyeY + eyeR * 0.95f)
                    canvas.drawArc(eyeRect, 195f, 150f, false, eyePaint)
                }
            }
            OrbState.LISTENING -> {
                // Bright curious glowing oval eyes reacting to user voice
                val h = eyeR * (0.95f + smoothLevel * 0.45f)
                eyeRect.set(cx - eyeOffsetX - eyeR * 0.72f, eyeY - h, cx - eyeOffsetX + eyeR * 0.72f, eyeY + h)
                canvas.drawRoundRect(eyeRect, eyeR, eyeR, eyeFillPaint)
                eyeRect.set(cx + eyeOffsetX - eyeR * 0.72f, eyeY - h, cx + eyeOffsetX + eyeR * 0.72f, eyeY + h)
                canvas.drawRoundRect(eyeRect, eyeR, eyeR, eyeFillPaint)
            }
            OrbState.THINKING, OrbState.TRANSCRIBING -> {
                // Animated pulsing scanning LED eyes
                val shift = sin(phase * 1.8f).toFloat() * eyeR * 0.55f
                val pulse = 0.75f + 0.25f * sin(phase * 3f).toFloat()
                canvas.drawCircle(cx - eyeOffsetX + shift, eyeY, eyeR * 0.65f * pulse, eyeFillPaint)
                canvas.drawCircle(cx + eyeOffsetX + shift, eyeY, eyeR * 0.65f * pulse, eyeFillPaint)
            }
            OrbState.SPEAKING -> {
                // Happy talking eyes + bouncing voice mouth waveform
                eyeRect.set(cx - eyeOffsetX - eyeR, eyeY - eyeR * 0.75f, cx - eyeOffsetX + eyeR, eyeY + eyeR * 0.65f)
                canvas.drawArc(eyeRect, 195f, 150f, false, eyePaint)
                eyeRect.set(cx + eyeOffsetX - eyeR, eyeY - eyeR * 0.75f, cx + eyeOffsetX + eyeR, eyeY + eyeR * 0.65f)
                canvas.drawArc(eyeRect, 195f, 150f, false, eyePaint)
                val mouthW = visorW * 0.24f
                val mouthH = (visorH * 0.08f + smoothLevel * visorH * 0.18f)
                val mouthY = botCy + visorH * 0.22f
                mouthPath.reset()
                mouthPath.addRoundRect(
                    cx - mouthW / 2f, mouthY - mouthH / 2f,
                    cx + mouthW / 2f, mouthY + mouthH / 2f,
                    mouthH, mouthH, Path.Direction.CW
                )
                canvas.drawPath(mouthPath, eyeFillPaint)
            }
            OrbState.ERROR -> {
                // Cute X_X eyes
                val d = eyeR * 0.65f
                canvas.drawLine(cx - eyeOffsetX - d, eyeY - d, cx - eyeOffsetX + d, eyeY + d, eyePaint)
                canvas.drawLine(cx - eyeOffsetX + d, eyeY - d, cx - eyeOffsetX - d, eyeY + d, eyePaint)
                canvas.drawLine(cx + eyeOffsetX - d, eyeY - d, cx + eyeOffsetX + d, eyeY + d, eyePaint)
                canvas.drawLine(cx + eyeOffsetX + d, eyeY - d, cx + eyeOffsetX - d, eyeY + d, eyePaint)
            }
        }

        postInvalidateOnAnimation()
    }
}
