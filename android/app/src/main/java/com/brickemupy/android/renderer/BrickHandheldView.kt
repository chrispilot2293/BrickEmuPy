package com.brickemupy.android.renderer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.brickemupy.android.model.GlobalControlSettings
import com.brickemupy.android.model.LcdStyleConfig
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-performance hardware-accelerated View that renders the BrickEmuPy SVG faceplate,
 * 60 FPS animated LCD segments with selectable pixel/backlight/shadow colors,
 * multi-touch direct faceplate buttons, and two-finger pinch-to-zoom/pan.
 */
class BrickHandheldView(context: Context) : View(context) {

    var scene: BrickSvgScene? = null
        set(value) {
            if (field !== value) {
                field = value
                svgOutputVisibility.clear()
                activePointers.clear()
                pressedButtons.clear()
                resetViewport()
                invalidate()
            }
        }

    var lcdStyle: LcdStyleConfig = LcdStyleConfig()
        set(value) {
            field = value
            invalidate()
        }

    var resolvedDynamicPixelColor: Int? = null
    var resolvedDynamicReflectorColor: Int? = null

    var controlSettings: GlobalControlSettings = GlobalControlSettings()
        set(value) {
            field = value
            invalidate()
        }

    var fullScreenLcdMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                resetViewport()
                invalidate()
            }
        }

    /**
     * Enables ultra-fast Wear OS rendering: skips redundant drop-shadow double-pass, caps bitmap
     * size to the watch screen width, and uses crisp low-blur segment transitions.
     */
    var lowPowerWatchMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * When true (with fullScreenLcdMode on round Wear OS displays), curves top & bottom virtual-pet
     * status icons around the circular display bezel so icons are never clipped while maximizing the
     * central dot-matrix screen.
     */
    var circularArcIconsMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var onButtonPressed: ((String) -> Unit)? = null
    var onButtonReleased: ((String) -> Unit)? = null

    // Multi-touch pointer -> buttonId mapping
    private val activePointers = mutableMapOf<Int, String>()
    private val pressedButtons = mutableSetOf<String>()
    private val svgOutputVisibility = mutableMapOf<String, Boolean>()

    // Viewport zoom & pan state (normalized around fit-center)
    private var userScale = 1f
    private var userPanX = 0f
    private var userPanY = 0f
    private var isPanning = false
    private var lastPanFocusX = 0f
    private var lastPanFocusY = 0f

    // Reusable drawing objects (zero allocation in onDraw)
    private val sceneMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private val dstRect = RectF()
    private val lcdBgRect = RectF()
    private val tempPoint = FloatArray(2)
    private val expandedHitRect = RectF()

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val colorPixelPaint = Paint().apply {
        isAntiAlias = false
        isFilterBitmap = false
    }
    private val colorBitmapLock = Any()
    private var colorFrameBitmap: android.graphics.Bitmap? = null
    private val lcdBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val lcdBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val segFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val segStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val hitboxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val hitboxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val nextScale = (userScale * detector.scaleFactor).coerceIn(0.85f, 4.5f)
                val factor = nextScale / userScale
                userScale = nextScale
                val cx = width * 0.5f
                val cy = height * 0.5f
                userPanX = (userPanX - (detector.focusX - cx)) * factor + (detector.focusX - cx)
                userPanY = (userPanY - (detector.focusY - cy)) * factor + (detector.focusY - cy)
                clampPan()
                invalidate()
                return true
            }
        }
    )

    fun resetViewport() {
        userScale = 1f
        userPanX = 0f
        userPanY = 0f
        invalidate()
    }

    fun updateVram(vram: ByteArray, instant: Boolean = false) {
        val currentScene = scene ?: return
        val blur = when {
            instant -> 0f
            lowPowerWatchMode -> min(lcdStyle.motionBlur, 0.20f)
            else -> lcdStyle.motionBlur
        }
        val changed = currentScene.updateVramOpacities(vram, blur)
        if (changed || instant) {
            postInvalidateOnAnimation()
        }
    }

    fun updateColorFrame(pixelsArgb: IntArray, frameWidth: Int, frameHeight: Int) {
        if (frameWidth <= 0 || frameHeight <= 0 || pixelsArgb.size < frameWidth * frameHeight) return
        synchronized(colorBitmapLock) {
            var bmp = colorFrameBitmap
            if (bmp == null || bmp.isRecycled || bmp.width != frameWidth || bmp.height != frameHeight) {
                bmp?.recycle()
                bmp = android.graphics.Bitmap.createBitmap(frameWidth, frameHeight, android.graphics.Bitmap.Config.ARGB_8888)
                colorFrameBitmap = bmp
            }
            bmp.setPixels(pixelsArgb, 0, frameWidth, 0, 0, frameWidth, frameHeight)
        }
        postInvalidateOnAnimation()
    }

    fun clearColorFrame() {
        synchronized(colorBitmapLock) {
            colorFrameBitmap?.recycle()
            colorFrameBitmap = null
        }
        postInvalidateOnAnimation()
    }

    fun updateSvgOutput(elementId: String, visible: Boolean) {
        svgOutputVisibility[elementId] = visible
        postInvalidateOnAnimation()
    }

    fun setExternalButtonHighlight(buttonId: String, pressed: Boolean) {
        val changed = if (pressed) pressedButtons.add(buttonId) else pressedButtons.remove(buttonId)
        if (changed) postInvalidateOnAnimation()
    }

    private fun clampPan() {
        val maxPanX = width * (userScale - 0.5f).coerceAtLeast(0.4f)
        val maxPanY = height * (userScale - 0.5f).coerceAtLeast(0.4f)
        userPanX = userPanX.coerceIn(-maxPanX, maxPanX)
        userPanY = userPanY.coerceIn(-maxPanY, maxPanY)
    }

    private fun computeSceneMatrix(s: BrickSvgScene) {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)

        sceneMatrix.reset()
        if (fullScreenLcdMode) {
            val lcd = s.lcdDisplayBounds
            val srcW = lcd.width().coerceAtLeast(1f)
            val srcH = lcd.height().coerceAtLeast(1f)
            val padX = vw * 0.015f
            val padY = vh * 0.015f
            val availW = (vw - padX * 2f).coerceAtLeast(1f)
            val availH = (vh - padY * 2f).coerceAtLeast(1f)

            // Expand LCD display to fill the full screen width (bounded safely by height)
            val fitScale = min(availW / srcW, availH / srcH)
            val totalScale = fitScale * userScale
            val drawW = srcW * totalScale
            val drawH = srcH * totalScale

            val left = (vw - drawW) * 0.5f + userPanX
            val top = (vh - drawH) * 0.5f + userPanY

            lcdBgRect.set(left, top, left + drawW, top + drawH)
            sceneMatrix.postTranslate(-lcd.left, -lcd.top)
            sceneMatrix.postScale(totalScale, totalScale)
            sceneMatrix.postTranslate(left, top)
        } else {
            val pad = min(vw, vh) * 0.025f
            val availW = (vw - pad * 2f).coerceAtLeast(1f)
            val availH = (vh - pad * 2f).coerceAtLeast(1f)

            val fitScale = min(availW / s.viewBoxWidth, availH / s.viewBoxHeight)
            val totalScale = fitScale * userScale
            val drawW = s.viewBoxWidth * totalScale
            val drawH = s.viewBoxHeight * totalScale

            val left = (vw - drawW) * 0.5f + userPanX
            val top = (vh - drawH) * 0.5f + userPanY

            sceneMatrix.postScale(totalScale, totalScale)
            sceneMatrix.postTranslate(left, top)
        }
        sceneMatrix.invert(inverseMatrix)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = scene ?: return
        if (width <= 0 || height <= 0) return

        // Round Wear OS Full-Screen Circular Arc Icon mode (true-edge icons + corner-to-edge LCD!)
        if (fullScreenLcdMode && circularArcIconsMode && s.circularLayout != null) {
            dstRect.set(0f, 0f, width.toFloat(), height.toFloat())
            s.drawWatchFaceScene(
                canvas = canvas,
                drawBounds = dstRect,
                vram = null,
                style = lcdStyle,
                fullScreenLcd = true,
                isAmbient = false,
                ambientPixelColor = Color.WHITE,
                wrapIconsInArc = true,
                fillCircularBackground = true,
                topInsetFrac = 0f,
                bottomInsetFrac = 0f,
                useSegmentOpacities = true
            )
            return
        }

        computeSceneMatrix(s)

        val style = lcdStyle
        val activeColor = if (style.useDynamicMaterialColor && resolvedDynamicPixelColor != null) {
            resolvedDynamicPixelColor!!
        } else {
            style.activePixelColor.toInt()
        }
        val reflectorColor = if (style.useDynamicMaterialColor && resolvedDynamicReflectorColor != null) {
            resolvedDynamicReflectorColor!!
        } else if (style.useCustomReflector) {
            style.reflectorColor.toInt()
        } else {
            s.authenticReflectorColor
        }
        val ghostColor = if (style.useCustomGhostColor) style.ghostPixelColor.toInt() else activeColor
        val shadowColor = style.shadowColor.toInt()

        // High-res target width for cached body/overlay/ghost bitmaps (compact on Wear OS)
        val bmpTargetWidth = if (lowPowerWatchMode) {
            width.coerceIn(280, 560)
        } else {
            (width * 1.4f).roundToInt().coerceIn(720, 1400)
        }

        if (fullScreenLcdMode) {
            // Draw crisp edge-to-edge LCD reflector panel filling screen width
            val corner = min(lcdBgRect.width(), lcdBgRect.height()) * 0.04f
            lcdBgPaint.color = reflectorColor
            canvas.drawRoundRect(lcdBgRect, corner, corner, lcdBgPaint)
            lcdBorderPaint.color = Color.argb(60, 0, 0, 0)
            canvas.drawRoundRect(lcdBgRect, corner, corner, lcdBorderPaint)
        }

        canvas.save()
        if (fullScreenLcdMode) {
            canvas.clipRect(lcdBgRect)
        }
        canvas.concat(sceneMatrix)

        dstRect.set(0f, 0f, s.viewBoxWidth, s.viewBoxHeight)

        // 1. Handheld Body & Reflector layer (only in full handheld shell mode)
        if (!fullScreenLcdMode) {
            val bodyBmp = s.getBodyBitmap(bmpTargetWidth, style.useCustomReflector, reflectorColor)
            if (bodyBmp != null && !bodyBmp.isRecycled) {
                canvas.drawBitmap(bodyBmp, null, dstRect, bitmapPaint)
            }
        }

        // 1b. Native 128x128 RGB Color Tamagotchi framebuffer (S1C33 tamaemu)
        val drawnColorFrame = synchronized(colorBitmapLock) {
            val cbmp = colorFrameBitmap
            if (cbmp != null && !cbmp.isRecycled) {
                canvas.drawBitmap(cbmp, null, s.lcdDisplayBounds, colorPixelPaint)
                true
            } else {
                false
            }
        }

        if (!drawnColorFrame) {
            // 2. Cached static Ghost Segments layer cropped to lcdDisplayBounds (crisp on both Phone & Wear OS!)
            val ghostAlpha = (style.ghostOpacity * 255f).roundToInt().coerceIn(0, 120)
            if (ghostAlpha > 0) {
                val ghostTargetW = if (fullScreenLcdMode) {
                    width.coerceIn(360, 1024)
                } else {
                    bmpTargetWidth.coerceIn(360, 1024)
                }
                val ghostBmp = s.getGhostBitmap(ghostTargetW, ghostColor, ghostAlpha)
                if (ghostBmp != null && !ghostBmp.isRecycled) {
                    canvas.drawBitmap(ghostBmp, null, s.lcdDisplayBounds, bitmapPaint)
                }
            }

            // 3. LCD Drop Shadow pass (behind active segments; skipped in low-power watch mode for max FPS)
            val shadowOffset = if (!lowPowerWatchMode && style.shadowEnabled) style.shadowOffset else 0f
            if (shadowOffset > 0.05f && style.shadowOpacity > 0.005f) {
                canvas.save()
                canvas.translate(shadowOffset, shadowOffset)
                for (seg in s.segments) {
                    val o = seg.currentOpacity
                    if (o <= 0.01f) continue
                    val smooth = o * o * (3f - 2f * o)
                    val alpha = (smooth * style.shadowOpacity * 255f).roundToInt().coerceIn(0, 255)
                    if (alpha <= 0) continue
                    drawSegmentPrimitives(canvas, seg, shadowColor, alpha)
                }
                canvas.restore()
            }

            // 4. Active LCD Segments only (skipping all inactive segments!)
            val contrast = style.pixelContrast.coerceIn(0.4f, 1.0f)
            for (seg in s.segments) {
                val o = seg.currentOpacity
                if (o <= 0.004f) continue
                val smooth = o * o * (3f - 2f * o)
                if (smooth > 0.004f) {
                    val aAlpha = (smooth * contrast * 255f).roundToInt().coerceIn(0, 255)
                    if (aAlpha > 0) {
                        drawSegmentPrimitives(canvas, seg, activeColor, aAlpha)
                    }
                }
            }
        }

        // 4. Optional peripheral svg_output elements (LEDs / indicators)
        for ((elId, visible) in svgOutputVisibility) {
            if (!visible) continue
            val outBmp = s.getOutputBitmap(elId, bmpTargetWidth)
            if (outBmp != null && !outBmp.isRecycled) {
                canvas.drawBitmap(outBmp, null, dstRect, bitmapPaint)
            }
        }

        // 5. Optional glossy glass overlay on top of LCD (handheld shell mode)
        if (!fullScreenLcdMode) {
            val overlayBmp = s.getOverlayBitmap(bmpTargetWidth)
            if (overlayBmp != null && !overlayBmp.isRecycled) {
                canvas.drawBitmap(overlayBmp, null, dstRect, bitmapPaint)
            }
        }

        // 6. Optional Faceplate Hitbox outlines + live press ripple (handheld shell mode)
        val showHitboxes = !fullScreenLcdMode && controlSettings.showFaceplateHitboxes
        if (!fullScreenLcdMode && (showHitboxes || pressedButtons.isNotEmpty())) {
            val padFrac = controlSettings.faceplateHitboxPadding
            for (btn in s.buttonBounds) {
                val isPressed = btn.buttonId in pressedButtons
                if (!showHitboxes && !isPressed) continue

                val padX = btn.bounds.width() * padFrac
                val padY = btn.bounds.height() * padFrac
                expandedHitRect.set(
                    btn.bounds.left - padX,
                    btn.bounds.top - padY,
                    btn.bounds.right + padX,
                    btn.bounds.bottom + padY
                )
                val corner = min(expandedHitRect.width(), expandedHitRect.height()) * 0.35f
                if (isPressed) {
                    hitboxFillPaint.color = Color.argb(72, 255, 255, 255)
                    canvas.drawRoundRect(expandedHitRect, corner, corner, hitboxFillPaint)
                }
                if (showHitboxes) {
                    hitboxStrokePaint.color = if (isPressed) {
                        Color.argb(220, 124, 255, 178)
                    } else {
                        Color.argb(145, 255, 255, 255)
                    }
                    canvas.drawRoundRect(expandedHitRect, corner, corner, hitboxStrokePaint)
                }
            }
        }

        canvas.restore()
    }

    private fun drawSegmentPrimitives(canvas: Canvas, seg: LcdSegment, rgbColor: Int, alpha: Int) {
        val colorWithAlpha = (rgbColor and 0x00FFFFFF) or (alpha shl 24)
        if (seg.isFilledRectOnly) {
            segFillPaint.color = colorWithAlpha
            canvas.drawRect(seg.bounds, segFillPaint)
            return
        }
        for (prim in seg.primitives) {
            if (prim.hasFill) {
                segFillPaint.color = colorWithAlpha
                canvas.drawPath(prim.path, segFillPaint)
            }
            if (prim.hasStroke) {
                segStrokePaint.color = colorWithAlpha
                segStrokePaint.strokeWidth = prim.strokeWidth
                segStrokePaint.strokeCap = prim.strokeCap
                segStrokePaint.strokeJoin = prim.strokeJoin
                canvas.drawPath(prim.path, segStrokePaint)
            }
        }
    }

    private fun hitTestFaceplateButton(viewX: Float, viewY: Float): String? {
        val s = scene ?: return null
        if (fullScreenLcdMode || !controlSettings.directFaceplateTouch) return null

        tempPoint[0] = viewX
        tempPoint[1] = viewY
        inverseMatrix.mapPoints(tempPoint)
        val sx = tempPoint[0]
        val sy = tempPoint[1]

        val padFrac = controlSettings.faceplateHitboxPadding
        var bestId: String? = null
        var bestDistSq = Float.MAX_VALUE

        for (btn in s.buttonBounds) {
            val padX = btn.bounds.width() * padFrac
            val padY = btn.bounds.height() * padFrac
            if (sx >= btn.bounds.left - padX &&
                sx <= btn.bounds.right + padX &&
                sy >= btn.bounds.top - padY &&
                sy <= btn.bounds.bottom + padY
            ) {
                val dx = sx - btn.bounds.centerX()
                val dy = sy - btn.bounds.centerY()
                val distSq = dx * dx + dy * dy
                if (distSq < bestDistSq) {
                    bestDistSq = distSq
                    bestId = btn.buttonId
                }
            }
        }
        return bestId
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = scene ?: return false
        computeSceneMatrix(s)

        // Two-finger pinch zoom & pan (only when 2+ pointers are down without hitting faceplate buttons)
        if (event.pointerCount >= 2) {
            scaleDetector.onTouchEvent(event)
            val fx = (0 until event.pointerCount).map { event.getX(it) }.average().toFloat()
            val fy = (0 until event.pointerCount).map { event.getY(it) }.average().toFloat()
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Release any single-finger presses when transitioning to pinch-zoom
                    if (activePointers.isEmpty()) {
                        isPanning = true
                        lastPanFocusX = fx
                        lastPanFocusY = fy
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isPanning && !scaleDetector.isInProgress) {
                        val dx = fx - lastPanFocusX
                        val dy = fy - lastPanFocusY
                        if (abs(dx) < 200f && abs(dy) < 200f) {
                            userPanX += dx
                            userPanY += dy
                            clampPan()
                            invalidate()
                        }
                        lastPanFocusX = fx
                        lastPanFocusY = fy
                    }
                }
            }
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val hit = hitTestFaceplateButton(event.getX(idx), event.getY(idx))
                if (hit != null) {
                    isPanning = false
                    activePointers[pid] = hit
                    if (pressedButtons.add(hit)) {
                        onButtonPressed?.invoke(hit)
                        invalidate()
                    }
                } else if (event.pointerCount == 1 && userScale > 1.03f) {
                    // Allow single-finger pan when zoomed in and not pressing a button
                    isPanning = true
                    lastPanFocusX = event.getX(idx)
                    lastPanFocusY = event.getY(idx)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isPanning && event.pointerCount == 1 && activePointers.isEmpty()) {
                    val x = event.getX(0)
                    val y = event.getY(0)
                    userPanX += (x - lastPanFocusX)
                    userPanY += (y - lastPanFocusY)
                    lastPanFocusX = x
                    lastPanFocusY = y
                    clampPan()
                    invalidate()
                } else if (controlSettings.slideAcrossButtons && activePointers.isNotEmpty()) {
                    for (i in 0 until event.pointerCount) {
                        val pid = event.getPointerId(i)
                        val oldBtn = activePointers[pid] ?: continue
                        val newBtn = hitTestFaceplateButton(event.getX(i), event.getY(i))
                        if (newBtn != oldBtn) {
                            if (newBtn != null) {
                                activePointers[pid] = newBtn
                                releaseIfUnused(oldBtn)
                                if (pressedButtons.add(newBtn)) {
                                    onButtonPressed?.invoke(newBtn)
                                }
                            } else {
                                activePointers.remove(pid)
                                releaseIfUnused(oldBtn)
                            }
                            invalidate()
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val oldBtn = activePointers.remove(pid)
                if (oldBtn != null) {
                    releaseIfUnused(oldBtn)
                    invalidate()
                }
                if (event.pointerCount <= 1) {
                    isPanning = false
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                val toRelease = pressedButtons.toList()
                activePointers.clear()
                pressedButtons.clear()
                isPanning = false
                for (btn in toRelease) {
                    onButtonReleased?.invoke(btn)
                }
                invalidate()
            }
        }
        return true
    }

    private fun releaseIfUnused(buttonId: String) {
        if (buttonId !in activePointers.values) {
            if (pressedButtons.remove(buttonId)) {
                onButtonReleased?.invoke(buttonId)
            }
        }
    }
}
