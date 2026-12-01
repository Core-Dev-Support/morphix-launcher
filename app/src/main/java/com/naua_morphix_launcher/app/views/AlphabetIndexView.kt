package com.naua_morphix_launcher.app.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Вертикальная панель быстрого алфавитного перехода (как в HyperOS / MIUI).
 * Показывает только реально присутствующие в списке начальные символы и
 * позволяет мгновенно прокручивать меню приложений без лагов.
 */
class AlphabetIndexView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val activeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
    }

    private var letters: List<String> = emptyList()
    private var selectedIndex: Int = -1
    private var isTouching = false

    var onLetterSelected: ((letter: String, centerY: Float) -> Unit)? = null
    var onScrubEnd: (() -> Unit)? = null

    fun setLetters(newLetters: List<String>) {
        if (letters == newLetters) return
        letters = newLetters
        selectedIndex = -1
        visibility = if (letters.size >= 3) VISIBLE else GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (letters.isEmpty() || height <= 0 || width <= 0) return

        val padV = 6f * density
        val usableH = (height - padV * 2f).coerceAtLeast(1f)
        val step = usableH / letters.size
        val textSize = (step * 0.72f).coerceIn(8f * density, 12f * density)
        textPaint.textSize = textSize
        activeTextPaint.textSize = textSize * 1.15f

        if (isTouching) {
            val r = width / 2f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, pillPaint)
        }

        val cx = width / 2f
        val fm = textPaint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f

        for (i in letters.indices) {
            val cy = padV + step * (i + 0.5f)
            val paint = if (i == selectedIndex) activeTextPaint else textPaint
            canvas.drawText(letters[i], cx, cy + baselineOffset, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (letters.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isTouching = true
                updateSelection(event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateSelection(event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isTouching = false
                selectedIndex = -1
                invalidate()
                onScrubEnd?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateSelection(y: Float) {
        val padV = 6f * density
        val usableH = (height - padV * 2f).coerceAtLeast(1f)
        val rawIdx = ((y - padV) / usableH * letters.size).toInt()
        val idx = rawIdx.coerceIn(0, letters.lastIndex)
        if (idx != selectedIndex) {
            selectedIndex = idx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            } else {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            val step = usableH / letters.size
            val centerY = padV + step * (idx + 0.5f)
            onLetterSelected?.invoke(letters[idx], centerY)
            invalidate()
        }
    }
}
