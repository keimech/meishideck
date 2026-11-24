package com.businesscard.scanner.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * カメラプレビュー上に重ねて表示する名刺ガイドオーバーレイ。
 * 中央に日本の標準名刺比率（91:55）の角丸矩形を切り抜き、周囲を半透明ダークでマスクした上で
 * 四隅にホワイトの L 字コーナーマーカーを描画する。
 */
class CardGuideOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val cornerRadiusPx = 14f * density
    private val cornerArmLengthPx = 26f * density

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SCRIM_COLOR
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BORDER_COLOR
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val frameRect = RectF()
    private val maskPath = Path()
    private val cornersPath = Path()
    private var resolvedRadius = cornerRadiusPx

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val viewWidth = w.toFloat()
        val viewHeight = h.toFloat()

        var frameWidth = viewWidth * WIDTH_FRACTION
        var frameHeight = frameWidth / CARD_ASPECT_RATIO

        val maxFrameHeight = viewHeight * MAX_HEIGHT_FRACTION
        if (frameHeight > maxFrameHeight) {
            frameHeight = maxFrameHeight
            frameWidth = frameHeight * CARD_ASPECT_RATIO
        }

        val left = (viewWidth - frameWidth) / 2f
        val centerY = viewHeight * VERTICAL_CENTER_FRACTION
        val top = (centerY - frameHeight / 2f).coerceAtLeast(0f)
        val right = left + frameWidth
        val bottom = (top + frameHeight).coerceAtMost(viewHeight)

        frameRect.set(left, top, right, bottom)

        val arm = cornerArmLengthPx.coerceAtMost(minOf(frameWidth, frameHeight) * 0.35f)
        resolvedRadius = cornerRadiusPx.coerceAtMost(arm * 0.6f)

        maskPath.reset()
        maskPath.fillType = Path.FillType.EVEN_ODD
        maskPath.addRect(0f, 0f, viewWidth, viewHeight, Path.Direction.CW)
        maskPath.addRoundRect(frameRect, resolvedRadius, resolvedRadius, Path.Direction.CW)

        cornersPath.reset()
        val r = resolvedRadius
        val d = r * 2f

        // 左上 L 字コーナー
        cornersPath.moveTo(left, top + arm)
        cornersPath.lineTo(left, top + r)
        cornersPath.arcTo(left, top, left + d, top + d, 180f, 90f, false)
        cornersPath.lineTo(left + arm, top)

        // 右上 L 字コーナー
        cornersPath.moveTo(right - arm, top)
        cornersPath.lineTo(right - r, top)
        cornersPath.arcTo(right - d, top, right, top + d, 270f, 90f, false)
        cornersPath.lineTo(right, top + arm)

        // 右下 L 字コーナー
        cornersPath.moveTo(right, bottom - arm)
        cornersPath.lineTo(right, bottom - r)
        cornersPath.arcTo(right - d, bottom - d, right, bottom, 0f, 90f, false)
        cornersPath.lineTo(right - arm, bottom)

        // 左下 L 字コーナー
        cornersPath.moveTo(left + arm, bottom)
        cornersPath.lineTo(left + r, bottom)
        cornersPath.arcTo(left, bottom - d, left + d, bottom, 90f, 90f, false)
        cornersPath.lineTo(left, bottom - arm)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frameRect.isEmpty) return

        canvas.drawPath(maskPath, scrimPaint)
        canvas.drawRoundRect(frameRect, resolvedRadius, resolvedRadius, borderPaint)
        canvas.drawPath(cornersPath, cornerPaint)
    }

    companion object {
        private const val CARD_ASPECT_RATIO = 91f / 55f
        private const val WIDTH_FRACTION = 0.86f
        private const val MAX_HEIGHT_FRACTION = 0.56f
        private const val VERTICAL_CENTER_FRACTION = 0.47f
        private val SCRIM_COLOR = Color.argb(0x88, 0x09, 0x0D, 0x16)
        private const val BORDER_COLOR = 0x40FFFFFF
    }
}
