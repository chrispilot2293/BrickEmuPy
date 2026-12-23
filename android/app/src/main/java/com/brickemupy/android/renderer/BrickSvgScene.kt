package com.brickemupy.android.renderer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.core.graphics.PathParser
import com.caverock.androidsvg.SVG
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Single geometric primitive inside an LCD segment (filled path, stroked path, rect, circle, etc.).
 */
data class SegmentPrimitive(
    val path: Path,
    val hasFill: Boolean,
    val hasStroke: Boolean,
    val strokeWidth: Float,
    val strokeCap: Paint.Cap,
    val strokeJoin: Paint.Join
)

/**
 * One LCD segment mapped to (ramByte, ramBit) in emulator VRAM.
 */
class LcdSegment(
    val ramByte: Int,
    val ramBit: Int,
    val primitives: List<SegmentPrimitive>,
    val bounds: RectF = RectF(),
    var currentOpacity: Float = 0f,
    val isFilledRectOnly: Boolean = false
)

/**
 * Partitioned virtual-pet LCD geometry separating the central dot-matrix grid from top/bottom
 * status icons so circular watches (e.g. Pixel Watch) can wrap icons along the curved bezel edges.
 */
data class CircularLcdLayout(
    val matrixSegments: List<LcdSegment>,
    val matrixBounds: RectF,
    val topIcons: List<LcdSegment>,
    val bottomIcons: List<LcdSegment>
)

/**
 * Faceplate interactive button region parsed from SVG element IDs.
 */
data class FaceplateButtonBounds(
    val buttonId: String,
    val bounds: RectF
)

/**
 * Complete parsed handheld SVG scene ready for 60 FPS GPU-accelerated LCD rendering.
 */
class BrickSvgScene(
    val viewBoxWidth: Float,
    val viewBoxHeight: Float,
    val originalSvgXml: String,
    val bodyTemplateSvgXml: String,
    val overlaySvgXml: String?,
    val svgOutputXmls: Map<String, String>,
    val segments: List<LcdSegment>,
    val buttonBounds: List<FaceplateButtonBounds>,
    val hasReflectorElement: Boolean,
    val lcdDisplayBounds: RectF,
    val authenticReflectorColor: Int,
    val circularLayout: CircularLcdLayout? = null
) {
    private var cachedBodyBitmap: Bitmap? = null
    private var cachedReflectorKey: String? = null
    private var cachedOverlayBitmap: Bitmap? = null
    private var cachedGhostBitmap: Bitmap? = null
    private var cachedGhostKey: String? = null
    private var cachedMatrixGhostBitmap: Bitmap? = null
    private var cachedMatrixGhostKey: String? = null
    private val cachedOutputBitmaps = mutableMapOf<String, Bitmap>()

    // Reusable per-scene paints & cached circular-arc geometry (zero allocations in watch onDraw!)
    private val sceneFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sceneStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val aodFillPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
        isDither = false
        isFilterBitmap = false
    }
    private val aodStrokePaint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = false
        isDither = false
        isFilterBitmap = false
    }
    private val sceneBmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sceneTmpRect = RectF()

    private class CachedArcGeometry(
        val key: String,
        val matRect: RectF,
        val matScale: Float,
        val iconTargetSize: Float,
        val topPlacements: List<Triple<LcdSegment, Float, Float>>,
        val botPlacements: List<Triple<LcdSegment, Float, Float>>
    )

    private var cachedArcGeo: CachedArcGeometry? = null

    fun getGhostBitmap(targetLcdWidth: Int, ghostColor: Int, ghostAlpha: Int): Bitmap? {
        val lcd = lcdDisplayBounds
        val lcdW = lcd.width()
        val lcdH = lcd.height()
        if (ghostAlpha <= 0 || lcdW <= 0f || lcdH <= 0f) return null
        val safeW = targetLcdWidth.coerceIn(320, 1024)
        val key = "${safeW}_${ghostColor}_${ghostAlpha}"
        cachedGhostBitmap?.let {
            if (cachedGhostKey == key && !it.isRecycled) return it
        }
        val aspect = lcdH / lcdW
        val safeH = (safeW * aspect).toInt().coerceIn(200, 1400)
        val bmp = runCatching { Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return null
        val c = Canvas(bmp)
        val scaleX = safeW.toFloat() / lcdW
        val scaleY = safeH.toFloat() / lcdH
        c.scale(scaleX, scaleY)
        c.translate(-lcd.left, -lcd.top)
        val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.FILL
            this.color = (ghostColor and 0x00FFFFFF) or (ghostAlpha shl 24)
        }
        val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            this.color = (ghostColor and 0x00FFFFFF) or (ghostAlpha shl 24)
        }
        for (seg in segments) {
            for (prim in seg.primitives) {
                if (prim.hasFill) c.drawPath(prim.path, fillP)
                if (prim.hasStroke) {
                    strokeP.strokeWidth = prim.strokeWidth
                    strokeP.strokeCap = prim.strokeCap
                    strokeP.strokeJoin = prim.strokeJoin
                    c.drawPath(prim.path, strokeP)
                }
            }
        }
        cachedGhostBitmap = bmp
        cachedGhostKey = key
        return bmp
    }

    fun getMatrixGhostBitmap(targetWidth: Int, ghostColor: Int, ghostAlpha: Int): Bitmap? {
        val layout = circularLayout ?: return null
        val mat = layout.matrixBounds
        val matW = mat.width()
        val matH = mat.height()
        if (ghostAlpha <= 0 || matW <= 0f || matH <= 0f) return null
        val safeW = targetWidth.coerceIn(240, 720)
        val key = "${safeW}_${ghostColor}_${ghostAlpha}"
        cachedMatrixGhostBitmap?.let {
            if (cachedMatrixGhostKey == key && !it.isRecycled) return it
        }
        val aspect = matH / matW
        val safeH = (safeW * aspect).toInt().coerceIn(120, 720)
        val bmp = runCatching { Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return null
        val c = Canvas(bmp)
        c.scale(safeW.toFloat() / matW, safeH.toFloat() / matH)
        c.translate(-mat.left, -mat.top)
        val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.FILL
            this.color = (ghostColor and 0x00FFFFFF) or (ghostAlpha shl 24)
        }
        val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            this.color = (ghostColor and 0x00FFFFFF) or (ghostAlpha shl 24)
        }
        for (seg in layout.matrixSegments) {
            for (prim in seg.primitives) {
                if (prim.hasFill) c.drawPath(prim.path, fillP)
                if (prim.hasStroke) {
                    strokeP.strokeWidth = prim.strokeWidth
                    strokeP.strokeCap = prim.strokeCap
                    strokeP.strokeJoin = prim.strokeJoin
                    c.drawPath(prim.path, strokeP)
                }
            }
        }
        cachedMatrixGhostBitmap = bmp
        cachedMatrixGhostKey = key
        return bmp
    }

    fun getBodyBitmap(targetWidth: Int, useCustomReflector: Boolean, reflectorColor: Int): Bitmap? {
        val key = "${targetWidth}_${useCustomReflector}_${reflectorColor}"
        if (cachedBodyBitmap != null && cachedReflectorKey == key) {
            return cachedBodyBitmap
        }
        val svgXml = if (useCustomReflector && hasReflectorElement) {
            recolorReflector(bodyTemplateSvgXml, reflectorColor)
        } else {
            bodyTemplateSvgXml
        }
        val bmp = renderSvgToBitmap(svgXml, viewBoxWidth, viewBoxHeight, targetWidth)
        if (bmp != null) {
            cachedBodyBitmap = bmp
            cachedReflectorKey = key
        }
        return cachedBodyBitmap
    }

    fun getOverlayBitmap(targetWidth: Int): Bitmap? {
        val xml = overlaySvgXml ?: return null
        cachedOverlayBitmap?.let {
            if (it.width == targetWidth && !it.isRecycled) return it
        }
        val bmp = renderSvgToBitmap(xml, viewBoxWidth, viewBoxHeight, targetWidth)
        if (bmp != null) {
            cachedOverlayBitmap = bmp
        }
        return cachedOverlayBitmap
    }

    fun getOutputBitmap(elementId: String, targetWidth: Int): Bitmap? {
        val xml = svgOutputXmls[elementId] ?: return null
        cachedOutputBitmaps[elementId]?.let {
            if (it.width == targetWidth && !it.isRecycled) return it
        }
        val bmp = renderSvgToBitmap(xml, viewBoxWidth, viewBoxHeight, targetWidth)
        if (bmp != null) {
            cachedOutputBitmaps[elementId] = bmp
        }
        return cachedOutputBitmaps[elementId]
    }

    /**
     * Computes the exact (leftPx, topPx, scale) transform used when fitting the handheld SVG into
     * an output canvas of (outWidth, outHeight). Shared between renderCompositeBitmap and Frameless
     * Home Screen Widget SVG button hitbox mapping so touch areas match the drawn buttons 1:1.
     */
    fun computeDeviceFitTransform(outWidth: Float, outHeight: Float): Triple<Float, Float, Float> {
        val scale = min(
            outWidth / viewBoxWidth.coerceAtLeast(1f),
            outHeight / viewBoxHeight.coerceAtLeast(1f)
        )
        val drawW = viewBoxWidth * scale
        val drawH = viewBoxHeight * scale
        val left = (outWidth - drawW) * 0.5f
        val top = (outHeight - drawH) * 0.5f
        return Triple(left, top, scale)
    }

    /**
     * Renders a complete composite Bitmap (either full device SVG UI or full-width LCD mode)
     * with live VRAM segments and selected LCD colors. Used by live Android Home Screen Widgets.
     */
    fun renderCompositeBitmap(
        outWidth: Int,
        outHeight: Int,
        vram: ByteArray?,
        style: com.brickemupy.android.model.LcdStyleConfig,
        fullScreenLcd: Boolean,
        dynamicPixelColor: Int? = null,
        dynamicReflectorColor: Int? = null,
        colorFramePixels: IntArray? = null,
        colorW: Int = 128,
        colorH: Int = 128
    ): Bitmap {
        val safeW = outWidth.coerceIn(160, 720)
        val safeH = outHeight.coerceIn(160, 900)
        val bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val activeColor = if (style.useDynamicMaterialColor && dynamicPixelColor != null) {
            dynamicPixelColor
        } else {
            style.activePixelColor.toInt()
        }
        val reflectorColor = if (style.useDynamicMaterialColor && dynamicReflectorColor != null) {
            dynamicReflectorColor
        } else if (style.useCustomReflector) {
            style.reflectorColor.toInt()
        } else {
            authenticReflectorColor
        }
        val ghostColor = if (style.useCustomGhostColor) style.ghostPixelColor.toInt() else activeColor
        val shadowColor = style.shadowColor.toInt()

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        canvas.save()
        if (fullScreenLcd) {
            val src = lcdDisplayBounds
            val pad = min(safeW, safeH) * 0.02f
            val scale = min((safeW - pad * 2f) / src.width().coerceAtLeast(1f), (safeH - pad * 2f) / src.height().coerceAtLeast(1f))
            val drawW = src.width() * scale
            val drawH = src.height() * scale
            val left = (safeW - drawW) * 0.5f
            val top = (safeH - drawH) * 0.5f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.style = Paint.Style.FILL
                this.color = if (colorFramePixels != null) android.graphics.Color.BLACK else reflectorColor
            }
            val bgRect = RectF(left, top, left + drawW, top + drawH)
            val radius = min(drawW, drawH) * 0.06f
            canvas.drawRoundRect(bgRect, radius, radius, bgPaint)

            canvas.translate(left - src.left * scale, top - src.top * scale)
            canvas.scale(scale, scale)
        } else {
            val (left, top, scale) = computeDeviceFitTransform(safeW.toFloat(), safeH.toFloat())
            canvas.translate(left, top)
            canvas.scale(scale, scale)

            val bodyBmp = getBodyBitmap(safeW, style.useCustomReflector, reflectorColor)
            if (bodyBmp != null && !bodyBmp.isRecycled) {
                canvas.drawBitmap(bodyBmp, null, RectF(0f, 0f, viewBoxWidth, viewBoxHeight), bmpPaint)
            }
        }

        if (colorFramePixels != null && colorFramePixels.size >= colorW * colorH) {
            val colorBmp = Bitmap.createBitmap(colorW, colorH, Bitmap.Config.ARGB_8888)
            colorBmp.setPixels(colorFramePixels, 0, colorW, 0, 0, colorW, colorH)
            val pixelPaint = Paint().apply {
                isFilterBitmap = false
                isAntiAlias = false
            }
            canvas.drawBitmap(colorBmp, null, lcdDisplayBounds, pixelPaint)
            colorBmp.recycle()
            canvas.restore()
            return bmp
        }

        val ramSize = vram?.size ?: 0
        val ghostAlpha = (style.ghostOpacity * 255f).toInt().coerceIn(0, 120)
        val activeAlpha = (style.pixelContrast.coerceIn(0.4f, 1.0f) * 255f).toInt().coerceIn(0, 255)
        val shadowAlpha = (style.shadowOpacity * 255f).toInt().coerceIn(0, 255)

        // Cached static ghost layer cropped to lcdDisplayBounds (1 crisp bitmap blit)
        if (ghostAlpha > 0) {
            val ghostBmp = getGhostBitmap(safeW.coerceIn(360, 720), ghostColor, ghostAlpha)
            if (ghostBmp != null && !ghostBmp.isRecycled) {
                canvas.drawBitmap(ghostBmp, null, lcdDisplayBounds, bmpPaint)
            }
        }

        // Shadow pass (active segments only)
        if (style.shadowEnabled && style.shadowOffset > 0.05f && shadowAlpha > 0 && ramSize > 0) {
            canvas.save()
            canvas.translate(style.shadowOffset, style.shadowOffset)
            val c = (shadowColor and 0x00FFFFFF) or (shadowAlpha shl 24)
            fillPaint.color = c
            strokePaint.color = c
            for (seg in segments) {
                if (seg.ramByte < ramSize && ((vram!![seg.ramByte].toInt() ushr seg.ramBit) and 1) == 1) {
                    for (prim in seg.primitives) {
                        if (prim.hasFill) canvas.drawPath(prim.path, fillPaint)
                        if (prim.hasStroke) {
                            strokePaint.strokeWidth = prim.strokeWidth
                            strokePaint.strokeCap = prim.strokeCap
                            strokePaint.strokeJoin = prim.strokeJoin
                            canvas.drawPath(prim.path, strokePaint)
                        }
                    }
                }
            }
            canvas.restore()
        }

        // Active segments pass only
        if (ramSize > 0) {
            val colorInt = (activeColor and 0x00FFFFFF) or (activeAlpha shl 24)
            fillPaint.color = colorInt
            strokePaint.color = colorInt
            for (seg in segments) {
                if (seg.ramByte < ramSize && (((vram!![seg.ramByte].toInt() ushr seg.ramBit) and 1) == 1)) {
                    for (prim in seg.primitives) {
                        if (prim.hasFill) canvas.drawPath(prim.path, fillPaint)
                        if (prim.hasStroke) {
                            strokePaint.strokeWidth = prim.strokeWidth
                            strokePaint.strokeCap = prim.strokeCap
                            strokePaint.strokeJoin = prim.strokeJoin
                            canvas.drawPath(prim.path, strokePaint)
                        }
                    }
                }
            }
        }

        if (!fullScreenLcd) {
            val overlayBmp = getOverlayBitmap(safeW)
            if (overlayBmp != null && !overlayBmp.isRecycled) {
                canvas.drawBitmap(overlayBmp, null, RectF(0f, 0f, viewBoxWidth, viewBoxHeight), bmpPaint)
            }
        }

        canvas.restore()
        return bmp
    }

    /**
     * Direct Canvas renderer for the Wear OS Watch Face & Circular Wear OS Full-Screen Mode:
     * - Interactive mode: renders edge-to-edge circular Fill Screen (with optional Circular Arc
     *   Icon Wrapping so top/bottom virtual-pet status icons curve along the round watch bezel
     *   without ever getting clipped!), straight Full-Screen LCD, or full Device Shell.
     * - Always-On Display (AOD) mode: renders pure AMOLED #000000 black with ZERO ghost glow and
     *   inverts active LCD pixels + arc icons to pure white or selected color (+ burn-in shift).
     */
    fun drawWatchFaceScene(
        canvas: Canvas,
        drawBounds: RectF,
        vram: ByteArray?,
        style: com.brickemupy.android.model.LcdStyleConfig,
        fullScreenLcd: Boolean,
        isAmbient: Boolean,
        ambientPixelColor: Int,
        burnInShiftX: Float = 0f,
        burnInShiftY: Float = 0f,
        wrapIconsInArc: Boolean = false,
        fillCircularBackground: Boolean = false,
        topInsetFrac: Float = 0.08f,
        bottomInsetFrac: Float = 0.08f,
        useSegmentOpacities: Boolean = false
    ) {
        val w = drawBounds.width()
        val h = drawBounds.height()
        if (w <= 4f || h <= 4f) return

        // Use Circular Arc Icon layout whenever enabled and this handheld has separable dot-matrix + top/bottom icons
        val arcLayout = circularLayout
        if (fullScreenLcd && wrapIconsInArc && arcLayout != null) {
            drawCircularArcScene(
                canvas = canvas,
                drawBounds = drawBounds,
                layout = arcLayout,
                vram = vram,
                style = style,
                isAmbient = isAmbient,
                ambientPixelColor = ambientPixelColor,
                burnInShiftX = burnInShiftX,
                burnInShiftY = burnInShiftY,
                fillCircularBackground = fillCircularBackground,
                topInsetFrac = topInsetFrac,
                bottomInsetFrac = bottomInsetFrac,
                useSegmentOpacities = useSegmentOpacities
            )
            return
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
        val ramSize = vram?.size ?: 0
        val diameter = min(w, h)
        val cx = drawBounds.centerX()
        val cy = drawBounds.centerY()
        val radius = diameter * 0.5f

        val topInsetPx = h * topInsetFrac.coerceIn(0f, 0.35f)
        val bottomInsetPx = h * bottomInsetFrac.coerceIn(0f, 0.35f)
        val innerTop = drawBounds.top + topInsetPx
        val innerBottom = drawBounds.bottom - bottomInsetPx
        val innerH = (innerBottom - innerTop).coerceAtLeast(16f)
        val innerW = if (fillCircularBackground) diameter * 0.88f else w

        canvas.save()
        if (isAmbient) {
            val src = lcdDisplayBounds
            val scale = min(innerW / src.width().coerceAtLeast(1f), innerH / src.height().coerceAtLeast(1f))
            val drawW = src.width() * scale
            val drawH = src.height() * scale
            val shiftX = kotlin.math.round(burnInShiftX)
            val shiftY = kotlin.math.round(burnInShiftY)
            val left = kotlin.math.round(cx - drawW * 0.5f) + shiftX
            val top = kotlin.math.round(innerTop + (innerH - drawH) * 0.5f) + shiftY

            canvas.translate(left - src.left * scale, top - src.top * scale)
            canvas.scale(scale, scale)

            if (ramSize > 0 || useSegmentOpacities) {
                val aodColor = (0xFF shl 24) or (ambientPixelColor and 0x00FFFFFF)
                aodFillPaint.color = aodColor
                aodStrokePaint.color = aodColor
                val pad = (0.28f / scale).coerceAtLeast(0f)
                for (seg in segments) {
                    val active = if (useSegmentOpacities) seg.currentOpacity > 0.15f else (
                        seg.ramByte < ramSize && (((vram!![seg.ramByte].toInt() ushr seg.ramBit) and 1) == 1)
                        )
                    if (active) {
                        if (seg.isFilledRectOnly) {
                            val p = min(pad, seg.bounds.width() * 0.08f)
                            sceneTmpRect.set(seg.bounds.left - p, seg.bounds.top - p, seg.bounds.right + p, seg.bounds.bottom + p)
                            canvas.drawRect(sceneTmpRect, aodFillPaint)
                        } else {
                            drawSegmentFast(canvas, seg, aodFillPaint, aodStrokePaint)
                        }
                    }
                }
            }
            canvas.restore()
            return
        }

        // Interactive Watch Face rendering
        val activeColor = style.activePixelColor.toInt()
        val reflectorColor = if (style.useCustomReflector) style.reflectorColor.toInt() else authenticReflectorColor
        val ghostColor = if (style.useCustomGhostColor) style.ghostPixelColor.toInt() else activeColor
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (fullScreenLcd) {
            val src = lcdDisplayBounds
            val scale = min(innerW / src.width().coerceAtLeast(1f), innerH / src.height().coerceAtLeast(1f))
            val drawW = src.width() * scale
            val drawH = src.height() * scale
            val left = cx - drawW * 0.5f
            val top = innerTop + (innerH - drawH) * 0.5f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.style = Paint.Style.FILL
                this.color = reflectorColor
            }
            if (fillCircularBackground) {
                canvas.drawCircle(cx, cy, radius, bgPaint)
                val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.style = Paint.Style.STROKE
                    this.strokeWidth = diameter * 0.012f
                    this.color = 0x33000000
                }
                canvas.drawCircle(cx, cy, radius - rimPaint.strokeWidth * 0.5f, rimPaint)
            } else {
                val bgRect = RectF(left - 6f, top - 6f, left + drawW + 6f, top + drawH + 6f)
                val corner = min(drawW, drawH) * 0.08f
                canvas.drawRoundRect(bgRect, corner, corner, bgPaint)
            }

            canvas.translate(left - src.left * scale, top - src.top * scale)
            canvas.scale(scale, scale)
        } else {
            val scale = min(innerW / viewBoxWidth.coerceAtLeast(1f), innerH / viewBoxHeight.coerceAtLeast(1f))
            val drawW = viewBoxWidth * scale
            val drawH = viewBoxHeight * scale
            val left = cx - drawW * 0.5f
            val top = innerTop + (innerH - drawH) * 0.5f
            canvas.translate(left, top)
            canvas.scale(scale, scale)

            val bodyBmp = getBodyBitmap(diameter.toInt().coerceIn(280, 480), style.useCustomReflector, reflectorColor)
            if (bodyBmp != null && !bodyBmp.isRecycled) {
                canvas.drawBitmap(bodyBmp, null, RectF(0f, 0f, viewBoxWidth, viewBoxHeight), bmpPaint)
            }
        }

        val ghostAlpha = (style.ghostOpacity * 255f).toInt().coerceIn(0, 120)
        if (ghostAlpha > 0) {
            val ghostBmp = getGhostBitmap(diameter.toInt().coerceIn(280, 480), ghostColor, ghostAlpha)
            if (ghostBmp != null && !ghostBmp.isRecycled) {
                canvas.drawBitmap(ghostBmp, null, lcdDisplayBounds, bmpPaint)
            }
        }

        if (ramSize > 0 || useSegmentOpacities) {
            val contrast = style.pixelContrast.coerceIn(0.4f, 1.0f)
            if (useSegmentOpacities) {
                for (seg in segments) {
                    val o = seg.currentOpacity
                    if (o <= 0.004f) continue
                    val smooth = o * o * (3f - 2f * o)
                    val alpha = (smooth * contrast * 255f).toInt().coerceIn(0, 255)
                    if (alpha > 0) {
                        val c = (activeColor and 0x00FFFFFF) or (alpha shl 24)
                        fillPaint.color = c
                        strokePaint.color = c
                        drawSegmentFast(canvas, seg, fillPaint, strokePaint)
                    }
                }
            } else {
                val activeAlpha = (contrast * 255f).toInt().coerceIn(0, 255)
                val colorInt = (activeColor and 0x00FFFFFF) or (activeAlpha shl 24)
                fillPaint.color = colorInt
                strokePaint.color = colorInt
                for (seg in segments) {
                    if (seg.ramByte < ramSize && (((vram!![seg.ramByte].toInt() ushr seg.ramBit) and 1) == 1)) {
                        drawSegmentFast(canvas, seg, fillPaint, strokePaint)
                    }
                }
            }
        }

        if (!fullScreenLcd) {
            val overlayBmp = getOverlayBitmap(diameter.toInt().coerceIn(280, 480))
            if (overlayBmp != null && !overlayBmp.isRecycled) {
                canvas.drawBitmap(overlayBmp, null, RectF(0f, 0f, viewBoxWidth, viewBoxHeight), bmpPaint)
            }
        }
        canvas.restore()
    }

    /**
     * Circular-Arc Watch Face & Round Watch LCD renderer:
     * Fills the round display with the LCD reflector, maximizes the central dot-matrix grid,
     * and curves the top & bottom status icons smoothly along the upper & lower circular edges
     * so NO icons are ever clipped by the round bezel!
     */
    private fun getOrComputeArcGeometry(
        layout: CircularLcdLayout,
        diameter: Float,
        radius: Float,
        baseCx: Float,
        baseCy: Float,
        topInsetFrac: Float,
        bottomInsetFrac: Float
    ): CachedArcGeometry {
        val key = "${diameter.toInt()}_${baseCx.toInt()}_${baseCy.toInt()}_${(topInsetFrac * 1000).toInt()}_${(bottomInsetFrac * 1000).toInt()}"
        cachedArcGeo?.let { if (it.key == key) return it }

        val mat = layout.matrixBounds
        val matW = mat.width().coerceAtLeast(1f)
        val matH = mat.height().coerceAtLeast(1f)
        val matAspect = matW / matH

        val iconTargetSize = (diameter * 0.085f).coerceIn(19f, 43f)
        val edgePad = diameter * 0.010f
        val trueArcR = (radius - iconTargetSize * 0.54f - edgePad).coerceAtLeast(radius * 0.72f)

        val topInsetPx = diameter * topInsetFrac.coerceIn(0f, 0.22f)
        val bottomInsetPx = diameter * bottomInsetFrac.coerceIn(0f, 0.22f)
        val yTopMin = (baseCy - radius) + topInsetPx + iconTargetSize * 0.54f + edgePad
        val yBotMax = (baseCy + radius) - bottomInsetPx - iconTargetSize * 0.54f + edgePad

        val arcRx = trueArcR
        val topRy = (baseCy - yTopMin).coerceIn(radius * 0.45f, trueArcR)
        val botRy = (yBotMax - baseCy).coerceIn(radius * 0.45f, trueArcR)

        val halfSpanDeg = if (matAspect >= 1.35f) 46f else 38f
        val placedIconRects = ArrayList<RectF>(layout.topIcons.size + layout.bottomIcons.size)

        fun computeArcPositions(
            icons: List<LcdSegment>,
            startDeg: Float,
            endDeg: Float,
            ry: Float
        ): List<Triple<LcdSegment, Float, Float>> {
            val n = icons.size
            if (n == 0) return emptyList()
            val out = ArrayList<Triple<LcdSegment, Float, Float>>(n)
            for (i in 0 until n) {
                val frac = if (n == 1) 0.5f else i.toFloat() / (n - 1).toFloat()
                val deg = startDeg + (endDeg - startDeg) * frac
                val rad = deg * (PI / 180.0)
                val ix = baseCx + arcRx * cos(rad).toFloat()
                val iy = baseCy + ry * sin(rad).toFloat()
                out.add(Triple(icons[i], ix, iy))
                val half = iconTargetSize * 0.50f
                placedIconRects.add(RectF(ix - half, iy - half, ix + half, iy + half))
            }
            return out
        }

        val topPlacements = computeArcPositions(layout.topIcons, -90f - halfSpanDeg, -90f + halfSpanDeg, topRy)
        val botPlacements = computeArcPositions(layout.bottomIcons, 90f + halfSpanDeg, 90f - halfSpanDeg, botRy)

        val safeTopY = (baseCy - radius) + topInsetPx + if (layout.topIcons.isNotEmpty()) iconTargetSize * 0.95f else edgePad
        val safeBotY = (baseCy + radius) - bottomInsetPx - if (layout.bottomIcons.isNotEmpty()) iconTargetSize * 0.95f else edgePad
        val matCy = if (topInsetFrac == 0f && bottomInsetFrac == 0f) baseCy else (safeTopY + safeBotY) * 0.5f

        val cornerLimitR = radius * 0.985f
        val dyOffset = kotlin.math.abs(matCy - baseCy)
        val qa = matAspect * matAspect + 1f
        val qb = 2f * dyOffset
        val qc = dyOffset * dyOffset - cornerLimitR * cornerLimitR
        val disc = (qb * qb - 4f * qa * qc).coerceAtLeast(0f)
        val maxHalfHFromCircle = ((-qb + sqrt(disc)) / (2f * qa)).coerceAtLeast(diameter * 0.15f)

        var drawH = (maxHalfHFromCircle * 2f).coerceAtMost((safeBotY - safeTopY).coerceAtLeast(diameter * 0.25f))
        var drawW = drawH * matAspect

        val gap = diameter * 0.008f
        val matRect = RectF()
        for (attempt in 0 until 8) {
            matRect.set(
                baseCx - drawW * 0.5f,
                matCy - drawH * 0.5f,
                baseCx + drawW * 0.5f,
                matCy + drawH * 0.5f
            )
            var collides = false
            for (ir in placedIconRects) {
                if (matRect.left - gap < ir.right && matRect.right + gap > ir.left &&
                    matRect.top - gap < ir.bottom && matRect.bottom + gap > ir.top
                ) {
                    collides = true
                    break
                }
            }
            if (!collides) break
            drawW *= 0.96f
            drawH *= 0.96f
        }
        matRect.set(
            baseCx - drawW * 0.5f,
            matCy - drawH * 0.5f,
            baseCx + drawW * 0.5f,
            matCy + drawH * 0.5f
        )

        val geo = CachedArcGeometry(
            key = key,
            matRect = matRect,
            matScale = drawW / matW,
            iconTargetSize = iconTargetSize,
            topPlacements = topPlacements,
            botPlacements = botPlacements
        )
        cachedArcGeo = geo
        return geo
    }

    private fun drawCircularArcScene(
        canvas: Canvas,
        drawBounds: RectF,
        layout: CircularLcdLayout,
        vram: ByteArray?,
        style: com.brickemupy.android.model.LcdStyleConfig,
        isAmbient: Boolean,
        ambientPixelColor: Int,
        burnInShiftX: Float,
        burnInShiftY: Float,
        fillCircularBackground: Boolean,
        topInsetFrac: Float,
        bottomInsetFrac: Float,
        useSegmentOpacities: Boolean
    ) {
        val w = drawBounds.width()
        val h = drawBounds.height()
        val diameter = min(w, h)
        val radius = diameter * 0.5f
        val baseCx = drawBounds.centerX()
        val baseCy = drawBounds.centerY()
        val shiftX = if (isAmbient) kotlin.math.round(burnInShiftX) else 0f
        val shiftY = if (isAmbient) kotlin.math.round(burnInShiftY) else 0f
        val cx = baseCx + shiftX
        val cy = baseCy + shiftY

        val activeColor = style.activePixelColor.toInt()
        val reflectorColor = if (style.useCustomReflector) style.reflectorColor.toInt() else authenticReflectorColor
        val ghostColor = if (style.useCustomGhostColor) style.ghostPixelColor.toInt() else activeColor
        val ghostAlpha = if (isAmbient) 0 else (style.ghostOpacity * 255f).toInt().coerceIn(0, 120)
        val contrast = style.pixelContrast.coerceIn(0.4f, 1.0f)
        val ramSize = vram?.size ?: 0

        val fillPaint = if (isAmbient) aodFillPaint else sceneFillPaint
        val strokePaint = if (isAmbient) aodStrokePaint else sceneStrokePaint
        val bmpPaint = sceneBmpPaint

        // 1. Edge-to-edge circular LCD reflector (skipped in pure-black AMOLED AOD)
        if (!isAmbient) {
            fillPaint.color = reflectorColor
            canvas.drawCircle(cx, cy, radius, fillPaint)
            if (fillCircularBackground) {
                strokePaint.color = 0x2B000000
                strokePaint.strokeWidth = diameter * 0.012f
                canvas.drawCircle(cx, cy, radius - strokePaint.strokeWidth * 0.5f, strokePaint)
            }
        }

        // 2. Cached circular-arc geometry (ZERO per-frame allocations!)
        val geo = getOrComputeArcGeometry(layout, diameter, radius, baseCx, baseCy, topInsetFrac, bottomInsetFrac)
        val mat = layout.matrixBounds
        val matRect = geo.matRect
        val matScale = geo.matScale
        val iconTargetSize = geo.iconTargetSize

        // 3. Draw central Dot-Matrix Grid (ghost + active pixels via ultra-fast drawRect path)
        canvas.save()
        val tx = if (isAmbient) kotlin.math.round(matRect.left) + shiftX else matRect.left + shiftX
        val ty = if (isAmbient) kotlin.math.round(matRect.top) + shiftY else matRect.top + shiftY
        canvas.translate(tx - mat.left * matScale, ty - mat.top * matScale)
        canvas.scale(matScale, matScale)

        if (!isAmbient && ghostAlpha > 0) {
            val ghostBmp = getMatrixGhostBitmap(diameter.toInt().coerceIn(280, 480), ghostColor, ghostAlpha)
            if (ghostBmp != null && !ghostBmp.isRecycled) {
                canvas.drawBitmap(ghostBmp, null, mat, bmpPaint)
            }
        }

        if (ramSize > 0 || useSegmentOpacities) {
            val baseColor = if (isAmbient) ambientPixelColor else activeColor
            val baseRgb = baseColor and 0x00FFFFFF
            if (useSegmentOpacities && !isAmbient) {
                val segs = layout.matrixSegments
                for (i in segs.indices) {
                    val seg = segs[i]
                    val o = seg.currentOpacity
                    if (o <= 0.004f) continue
                    val smooth = o * o * (3f - 2f * o)
                    val alpha = (smooth * contrast * 255f).toInt().coerceIn(0, 255)
                    if (alpha > 0) {
                        val c = baseRgb or (alpha shl 24)
                        fillPaint.color = c
                        if (seg.isFilledRectOnly) {
                            canvas.drawRect(seg.bounds, fillPaint)
                        } else {
                            strokePaint.color = c
                            drawSegmentFast(canvas, seg, fillPaint, strokePaint)
                        }
                    }
                }
            } else {
                val activeAlpha = if (isAmbient) 255 else (contrast * 255f).toInt().coerceIn(0, 255)
                val colorInt = baseRgb or (activeAlpha shl 24)
                fillPaint.color = colorInt
                strokePaint.color = colorInt
                val aodPad = if (isAmbient) (0.28f / matScale).coerceAtLeast(0f) else 0f
                val segs = layout.matrixSegments
                for (i in segs.indices) {
                    val seg = segs[i]
                    val active = if (useSegmentOpacities) seg.currentOpacity > 0.15f else (
                        seg.ramByte < ramSize && (((vram!![seg.ramByte].toInt() ushr seg.ramBit) and 1) == 1)
                        )
                    if (active) {
                        if (seg.isFilledRectOnly) {
                            if (isAmbient && aodPad > 0f) {
                                val p = min(aodPad, seg.bounds.width() * 0.08f)
                                sceneTmpRect.set(
                                    seg.bounds.left - p,
                                    seg.bounds.top - p,
                                    seg.bounds.right + p,
                                    seg.bounds.bottom + p
                                )
                                canvas.drawRect(sceneTmpRect, fillPaint)
                            } else {
                                canvas.drawRect(seg.bounds, fillPaint)
                            }
                        } else {
                            drawSegmentFast(canvas, seg, fillPaint, strokePaint)
                        }
                    }
                }
            }
        }
        canvas.restore()

        // 4. Draw Top & Bottom Status Icons curved along the true circular bezel edge
        fun drawArcIcons(placements: List<Triple<LcdSegment, Float, Float>>) {
            for (idx in placements.indices) {
                val (seg, ix, iy) = placements[idx]
                val b = seg.bounds
                val bw = b.width().coerceAtLeast(1f)
                val bh = b.height().coerceAtLeast(1f)
                val scale = min(iconTargetSize / bw, iconTargetSize / bh)

                canvas.save()
                val drawIx = if (isAmbient) kotlin.math.round(ix) + shiftX else ix + shiftX
                val drawIy = if (isAmbient) kotlin.math.round(iy) + shiftY else iy + shiftY
                canvas.translate(drawIx, drawIy)
                canvas.scale(scale, scale)
                canvas.translate(-b.centerX(), -b.centerY())

                if (!isAmbient && ghostAlpha > 0) {
                    val gc = (ghostColor and 0x00FFFFFF) or (ghostAlpha shl 24)
                    fillPaint.color = gc
                    strokePaint.color = gc
                    drawSegmentFast(canvas, seg, fillPaint, strokePaint)
                }

                val activeAlpha = if (useSegmentOpacities) {
                    val o = seg.currentOpacity
                    if (isAmbient) {
                        if (o > 0.15f) 255 else 0
                    } else {
                        val smooth = o * o * (3f - 2f * o)
                        (smooth * contrast * 255f).toInt().coerceIn(0, 255)
                    }
                } else {
                    val isOn = seg.ramByte < ramSize && (((vram!![seg.ramByte].toInt() ushr seg.ramBit) and 1) == 1)
                    if (isOn) {
                        if (isAmbient) 255 else (contrast * 255f).toInt().coerceIn(0, 255)
                    } else {
                        0
                    }
                }

                if (activeAlpha > 0) {
                    val baseColor = if (isAmbient) ambientPixelColor else activeColor
                    val c = (baseColor and 0x00FFFFFF) or (activeAlpha shl 24)
                    fillPaint.color = c
                    strokePaint.color = c
                    drawSegmentFast(canvas, seg, fillPaint, strokePaint)
                }
                canvas.restore()
            }
        }

        drawArcIcons(geo.topPlacements)
        drawArcIcons(geo.botPlacements)
    }

    private fun drawSegmentFast(canvas: Canvas, seg: LcdSegment, fillPaint: Paint, strokePaint: Paint) {
        if (seg.isFilledRectOnly) {
            canvas.drawRect(seg.bounds, fillPaint)
            return
        }
        for (prim in seg.primitives) {
            if (prim.hasFill) canvas.drawPath(prim.path, fillPaint)
            if (prim.hasStroke) {
                strokePaint.strokeWidth = prim.strokeWidth
                strokePaint.strokeCap = prim.strokeCap
                strokePaint.strokeJoin = prim.strokeJoin
                canvas.drawPath(prim.path, strokePaint)
            }
        }
    }

    fun recycle() {
        cachedBodyBitmap?.recycle()
        cachedBodyBitmap = null
        cachedOverlayBitmap?.recycle()
        cachedOverlayBitmap = null
        cachedGhostBitmap?.recycle()
        cachedGhostBitmap = null
        cachedMatrixGhostBitmap?.recycle()
        cachedMatrixGhostBitmap = null
        cachedOutputBitmaps.values.forEach { it.recycle() }
        cachedOutputBitmaps.clear()
    }

    companion object {
        private val SEGMENT_ID_REGEX = Regex("^(\\d+)_(\\d+)$")

        /**
         * Fixes minor SVG XML quirks (e.g. MiconKC32.svg missing xmlns:xlink).
         */
        fun sanitizeSvgXml(rawXml: String): String {
            var xml = rawXml.trimStart('\uFEFF')
            if (xml.contains("xlink:") && !xml.contains("xmlns:xlink")) {
                xml = xml.replaceFirst("<svg ", "<svg xmlns:xlink=\"http://www.w3.org/1999/xlink\" ")
            }
            return xml
        }

        private fun recolorReflector(bodyXml: String, argbColor: Int): String {
            val hex = String.format("#%06X", argbColor and 0xFFFFFF)
            val tagRegex = Regex("<([a-zA-Z0-9:_-]+)([^>]*\\bid=\"reflector\"[^>]*)>")
            val match = tagRegex.find(bodyXml) ?: return bodyXml
            val tag = match.groupValues[1]
            var attrs = match.groupValues[2]
            attrs = if (attrs.contains(Regex("\\bfill=\"[^\"]*\""))) {
                attrs.replace(Regex("\\bfill=\"[^\"]*\""), "fill=\"$hex\"")
            } else {
                "$attrs fill=\"$hex\""
            }
            return bodyXml.replaceRange(match.range, "<$tag$attrs>")
        }

        private fun renderSvgToBitmap(
            svgXml: String,
            vbW: Float,
            vbH: Float,
            targetWidth: Int
        ): Bitmap? {
            if (vbW <= 0f || vbH <= 0f || targetWidth <= 0) return null
            return runCatching {
                val svg = SVG.getFromString(svgXml)
                val safeW = targetWidth.coerceIn(256, 2048)
                val safeH = ((safeW * (vbH / vbW)).toInt()).coerceIn(256, 3072)
                svg.documentWidth = safeW.toFloat()
                svg.documentHeight = safeH.toFloat()
                if (svg.documentViewBox == null) {
                    svg.setDocumentViewBox(0f, 0f, vbW, vbH)
                }
                val bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                svg.renderToCanvas(canvas)
                bmp
            }.getOrNull()
        }

        /**
         * Parses an upstream BrickEmuPy SVG faceplate into:
         * 1. Pre-compiled native Android Paths for all LCD segments (0..255_0..7)
         * 2. Clean body SVG XML (with LCD segments & overlay removed)
         * 3. Optional overlay & peripheral svg_output XML fragments
         * 4. Exact bounding boxes for all declared button IDs
         */
        fun parse(
            rawSvgXml: String,
            buttonIds: Set<String>,
            svgOutputIds: Set<String>
        ): BrickSvgScene {
            val xml = sanitizeSvgXml(rawSvgXml)
            val factory = XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = false
            }

            // Fast pre-pass: if the SVG uses <use xlink:href="#..."> (e.g. Tamagotchi Uratama buttons &
            // reflector/segments referencing <defs> shapes at the bottom of the file), index all ID'd shapes first.
            val defShapesById = if (xml.contains("<use")) {
                collectShapesById(factory, xml)
            } else {
                emptyMap()
            }

            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            var viewBoxW = 1000f
            var viewBoxH = 1500f
            var hasReflector = false
            var authenticReflectorColor = 0xFFB8C4A8.toInt()
            val reflectorBounds = RectF()
            val allSegmentsBounds = RectF()

            val segments = mutableListOf<LcdSegment>()
            val buttonRects = mutableMapOf<String, RectF>()

            // Track active capture scopes
            var activeSegmentDepth = -1
            var activeSegmentByte = -1
            var activeSegmentBit = -1
            var activeSegmentPrimitives = mutableListOf<SegmentPrimitive>()
            var activeSegmentSimpleRect = false
            val matValues = FloatArray(9)

            var activeButtonDepth = -1
            var activeButtonId: String? = null
            var activeReflectorDepth = -1

            // XML reconstruction for body / overlay / svg_output
            val bodyBuilder = StringBuilder(xml.length)
            var skipBodyDepth = -1

            var overlayDepth = -1
            val overlayInnerBuilder = StringBuilder()

            var activeOutputDepth = -1
            var activeOutputId: String? = null
            val outputInnerBuilders = mutableMapOf<String, StringBuilder>()

            var defsDepth = -1
            val defsBuilder = StringBuilder()

            var svgOpenTagAttrs = ""

            val matrixStack = ArrayDeque<Matrix>()
            matrixStack.addLast(Matrix())

            var depth = 0
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        val tagName = parser.name
                        val attrs = LinkedHashMap<String, String>(parser.attributeCount)
                        for (i in 0 until parser.attributeCount) {
                            attrs[parser.getAttributeName(i)] = parser.getAttributeValue(i)
                        }
                        val id = attrs["id"] ?: ""

                        if (depth == 1 && tagName == "svg") {
                            val vb = attrs["viewBox"]?.trim()?.split(Regex("[\\s,]+"))
                            if (vb != null && vb.size == 4) {
                                viewBoxW = vb[2].toFloatOrNull() ?: viewBoxW
                                viewBoxH = vb[3].toFloatOrNull() ?: viewBoxH
                            } else {
                                viewBoxW = attrs["width"]?.replace("px", "")?.toFloatOrNull() ?: viewBoxW
                                viewBoxH = attrs["height"]?.replace("px", "")?.toFloatOrNull() ?: viewBoxH
                            }
                            svgOpenTagAttrs = buildAttrString(attrs)
                        }

                        if (id == "reflector") {
                            hasReflector = true
                            if (activeReflectorDepth == -1) activeReflectorDepth = depth
                            attrs["fill"]?.let { fillHex ->
                                if (fillHex.startsWith("#")) {
                                    runCatching { android.graphics.Color.parseColor(fillHex) }
                                        .getOrNull()?.let { authenticReflectorColor = it }
                                }
                            }
                        }

                        // Compute cumulative transform matrix
                        val parentMat = matrixStack.last()
                        val localMat = Matrix(parentMat)
                        attrs["transform"]?.let { t ->
                            val parsed = parseTransform(t)
                            localMat.preConcat(parsed)
                        }
                        matrixStack.addLast(localMat)

                        // Capture <defs> so overlay & svg_output can reuse gradients/filters
                        if (tagName == "defs" && defsDepth == -1) {
                            defsDepth = depth
                        }

                        // Detect segment start
                        val segMatch = if (activeSegmentDepth == -1) SEGMENT_ID_REGEX.matchEntire(id) else null
                        if (segMatch != null) {
                            val rByte = segMatch.groupValues[1].toIntOrNull()
                            val rBit = segMatch.groupValues[2].toIntOrNull()
                            if (rByte != null && rBit != null && rByte in 0..255 && rBit in 0..7) {
                                activeSegmentDepth = depth
                                activeSegmentByte = rByte
                                activeSegmentBit = rBit
                                activeSegmentPrimitives = mutableListOf()
                                activeSegmentSimpleRect = false
                                if (skipBodyDepth == -1) skipBodyDepth = depth
                            }
                        }

                        // Detect overlay start
                        if (id == "overlay" && overlayDepth == -1) {
                            overlayDepth = depth
                            if (skipBodyDepth == -1) skipBodyDepth = depth
                        }

                        // Detect svg_output start
                        if (id in svgOutputIds && activeOutputDepth == -1) {
                            activeOutputDepth = depth
                            activeOutputId = id
                            outputInnerBuilders[id] = StringBuilder()
                            if (skipBodyDepth == -1) skipBodyDepth = depth
                        }

                        // Detect button element start
                        if (id in buttonIds && activeButtonDepth == -1) {
                            activeButtonDepth = depth
                            activeButtonId = id
                        }

                        // Extract geometric primitives if inside a segment, button, or reflector
                        val needsGeometry = (activeSegmentDepth != -1) || (activeButtonDepth != -1) || (activeReflectorDepth != -1)
                        if (needsGeometry && (tagName in SHAPE_TAGS || tagName == "use")) {
                            val resolvedPath: Path?
                            val effectiveAttrs: Map<String, String>
                            var shapeTagForRectCheck = tagName
                            var shapeMatForRectCheck = localMat
                            if (tagName == "use") {
                                val refId = (attrs["xlink:href"] ?: attrs["href"])?.removePrefix("#")
                                val target = if (refId != null) defShapesById[refId] else null
                                if (target != null) {
                                    val useMat = Matrix(localMat)
                                    val ux = attrs["x"]?.toFloatOrNull() ?: 0f
                                    val uy = attrs["y"]?.toFloatOrNull() ?: 0f
                                    if (ux != 0f || uy != 0f) {
                                        useMat.preTranslate(ux, uy)
                                    }
                                    target.second["transform"]?.let { t ->
                                        useMat.preConcat(parseTransform(t))
                                    }
                                    resolvedPath = buildShapePath(target.first, target.second, useMat)
                                    shapeTagForRectCheck = target.first
                                    shapeMatForRectCheck = useMat
                                    // Merge target attributes with <use> overrides (fill/stroke)
                                    val merged = LinkedHashMap<String, String>(target.second)
                                    merged.putAll(attrs)
                                    effectiveAttrs = merged
                                } else {
                                    resolvedPath = null
                                    effectiveAttrs = attrs
                                }
                            } else {
                                resolvedPath = buildShapePath(tagName, attrs, localMat)
                                effectiveAttrs = attrs
                            }

                            if (resolvedPath != null) {
                                if (activeReflectorDepth != -1) {
                                    val r = RectF()
                                    resolvedPath.computeBounds(r, true)
                                    if (!r.isEmpty) {
                                        if (reflectorBounds.isEmpty) reflectorBounds.set(r) else reflectorBounds.union(r)
                                    }
                                }
                                if (activeSegmentDepth != -1) {
                                    val sr = RectF()
                                    resolvedPath.computeBounds(sr, true)
                                    if (!sr.isEmpty) {
                                        if (allSegmentsBounds.isEmpty) allSegmentsBounds.set(sr) else allSegmentsBounds.union(sr)
                                    }
                                    val strokeAttr = effectiveAttrs["stroke"]
                                    val hasStroke = !strokeAttr.isNullOrBlank() && strokeAttr != "none"
                                    val fillAttr = effectiveAttrs["fill"]
                                    val hasFill = when {
                                        fillAttr == "none" -> false
                                        !fillAttr.isNullOrBlank() -> true
                                        hasStroke -> false
                                        else -> true
                                    }
                                    val strokeWidth = effectiveAttrs["stroke-width"]?.toFloatOrNull() ?: 1.5f
                                    val cap = when (effectiveAttrs["stroke-linecap"]) {
                                        "round" -> Paint.Cap.ROUND
                                        "square" -> Paint.Cap.SQUARE
                                        else -> Paint.Cap.BUTT
                                    }
                                    val join = when (effectiveAttrs["stroke-linejoin"]) {
                                        "round" -> Paint.Join.ROUND
                                        "bevel" -> Paint.Join.BEVEL
                                        else -> Paint.Join.MITER
                                    }
                                    if (activeSegmentPrimitives.isEmpty() && hasFill && !hasStroke) {
                                        shapeMatForRectCheck.getValues(matValues)
                                        val axisAligned = kotlin.math.abs(matValues[Matrix.MSKEW_X]) < 1e-4f &&
                                            kotlin.math.abs(matValues[Matrix.MSKEW_Y]) < 1e-4f
                                        if (axisAligned) {
                                            activeSegmentSimpleRect = when (shapeTagForRectCheck) {
                                                "rect" -> (effectiveAttrs["rx"]?.toFloatOrNull() ?: 0f) == 0f &&
                                                    (effectiveAttrs["ry"]?.toFloatOrNull() ?: 0f) == 0f
                                                "path" -> isAxisAlignedRectPathData(effectiveAttrs["d"])
                                                else -> false
                                            }
                                        }
                                    } else {
                                        activeSegmentSimpleRect = false
                                    }
                                    activeSegmentPrimitives.add(
                                        SegmentPrimitive(
                                            path = resolvedPath,
                                            hasFill = hasFill,
                                            hasStroke = hasStroke,
                                            strokeWidth = strokeWidth,
                                            strokeCap = cap,
                                            strokeJoin = join
                                        )
                                    )
                                }
                                if (activeButtonDepth != -1 && activeButtonId != null) {
                                    val r = RectF()
                                    resolvedPath.computeBounds(r, true)
                                    if (!r.isEmpty) {
                                        val existing = buttonRects[activeButtonId!!]
                                        if (existing == null) {
                                            buttonRects[activeButtonId!!] = RectF(r)
                                        } else {
                                            existing.union(r)
                                        }
                                    }
                                }
                            }
                        }

                        // Rebuild XML streams
                        val openTag = "<$tagName${buildAttrString(attrs)}>"
                        if (skipBodyDepth == -1) {
                            bodyBuilder.append(openTag)
                        }
                        if (defsDepth != -1) {
                            defsBuilder.append(openTag)
                        }
                        if (overlayDepth != -1) {
                            overlayInnerBuilder.append(openTag)
                        }
                        if (activeOutputDepth != -1 && activeOutputId != null) {
                            outputInnerBuilders[activeOutputId]?.append(openTag)
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val text = parser.text
                        if (!text.isNullOrBlank()) {
                            val escaped = escapeXmlText(text)
                            if (skipBodyDepth == -1) bodyBuilder.append(escaped)
                            if (defsDepth != -1) defsBuilder.append(escaped)
                            if (overlayDepth != -1) overlayInnerBuilder.append(escaped)
                            if (activeOutputDepth != -1 && activeOutputId != null) {
                                outputInnerBuilders[activeOutputId]?.append(escaped)
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val tagName = parser.name
                        val closeTag = "</$tagName>"

                        if (skipBodyDepth == -1) {
                            bodyBuilder.append(closeTag)
                        }
                        if (defsDepth != -1) {
                            defsBuilder.append(closeTag)
                            if (depth == defsDepth) defsDepth = -1
                        }
                        if (overlayDepth != -1) {
                            overlayInnerBuilder.append(closeTag)
                            if (depth == overlayDepth) overlayDepth = -1
                        }
                        if (activeOutputDepth != -1 && activeOutputId != null) {
                            outputInnerBuilders[activeOutputId]?.append(closeTag)
                            if (depth == activeOutputDepth) {
                                activeOutputDepth = -1
                                activeOutputId = null
                            }
                        }

                        if (depth == activeSegmentDepth) {
                            if (activeSegmentPrimitives.isNotEmpty()) {
                                val segBounds = RectF()
                                val tmp = RectF()
                                for (prim in activeSegmentPrimitives) {
                                    prim.path.computeBounds(tmp, true)
                                    if (!tmp.isEmpty) {
                                        if (segBounds.isEmpty) segBounds.set(tmp) else segBounds.union(tmp)
                                    }
                                }
                                segments.add(
                                    LcdSegment(
                                        ramByte = activeSegmentByte,
                                        ramBit = activeSegmentBit,
                                        primitives = activeSegmentPrimitives,
                                        bounds = segBounds,
                                        isFilledRectOnly = activeSegmentSimpleRect && activeSegmentPrimitives.size == 1 && !segBounds.isEmpty
                                    )
                                )
                            }
                            activeSegmentDepth = -1
                            activeSegmentByte = -1
                            activeSegmentBit = -1
                            activeSegmentSimpleRect = false
                        }

                        if (depth == activeButtonDepth) {
                            activeButtonDepth = -1
                            activeButtonId = null
                        }

                        if (depth == activeReflectorDepth) {
                            activeReflectorDepth = -1
                        }

                        if (depth == skipBodyDepth) {
                            skipBodyDepth = -1
                        }

                        if (matrixStack.size > 1) {
                            matrixStack.removeLast()
                        }
                        depth--
                    }
                }
                eventType = parser.next()
            }

            val defsXml = defsBuilder.toString()
            val overlayXml = if (overlayInnerBuilder.isNotEmpty()) {
                "<svg$svgOpenTagAttrs>$defsXml$overlayInnerBuilder</svg>"
            } else {
                null
            }
            val outputXmls = outputInnerBuilders.mapValues { (_, sb) ->
                "<svg$svgOpenTagAttrs>$defsXml$sb</svg>"
            }

            val btnBoundsList = buttonRects.entries.map { (id, rect) ->
                FaceplateButtonBounds(id, rect)
            }

            // Determine clean LCD display bounding box for Full-Screen LCD Mode
            val lcdBounds = when {
                !reflectorBounds.isEmpty -> {
                    val merged = RectF(reflectorBounds)
                    if (!allSegmentsBounds.isEmpty) {
                        merged.union(allSegmentsBounds)
                    }
                    merged
                }
                !allSegmentsBounds.isEmpty -> {
                    val padX = allSegmentsBounds.width() * 0.045f
                    val padY = allSegmentsBounds.height() * 0.045f
                    RectF(
                        (allSegmentsBounds.left - padX).coerceAtLeast(0f),
                        (allSegmentsBounds.top - padY).coerceAtLeast(0f),
                        (allSegmentsBounds.right + padX).coerceAtMost(viewBoxW),
                        (allSegmentsBounds.bottom + padY).coerceAtMost(viewBoxH)
                    )
                }
                else -> RectF(0f, 0f, viewBoxW, viewBoxH)
            }

            val circularLayout = detectCircularLcdLayout(segments)

            return BrickSvgScene(
                viewBoxWidth = viewBoxW,
                viewBoxHeight = viewBoxH,
                originalSvgXml = xml,
                bodyTemplateSvgXml = bodyBuilder.toString(),
                overlaySvgXml = overlayXml,
                svgOutputXmls = outputXmls,
                segments = segments,
                buttonBounds = btnBoundsList,
                hasReflectorElement = hasReflector,
                lcdDisplayBounds = lcdBounds,
                authenticReflectorColor = authenticReflectorColor,
                circularLayout = circularLayout
            )
        }

        /**
         * Automatically detects virtual-pet dot-matrix grids (e.g. 32x16 vintage Tamagotchi/Digimon
         * or 32x30 SPLB32 Uratama/V3) with top & bottom status icon rows so round watches can wrap
         * those icons around the circular display edges without clipping.
         */
        internal fun detectCircularLcdLayout(segments: List<LcdSegment>): CircularLcdLayout? {
            if (segments.size < 130) return null
            val valid = segments.filter { !it.bounds.isEmpty && it.bounds.width() > 0.01f && it.bounds.height() > 0.01f }
            if (valid.size < 130) return null

            val widths = valid.map { it.bounds.width() }.sorted()
            val heights = valid.map { it.bounds.height() }.sorted()
            val medW = widths[widths.size / 2]
            val medH = heights[heights.size / 2]
            if (medW <= 0.01f || medH <= 0.01f) return null

            val small = ArrayList<LcdSegment>(valid.size)
            val large = ArrayList<LcdSegment>(16)
            for (seg in valid) {
                val w = seg.bounds.width()
                val h = seg.bounds.height()
                if (w > medW * 1.85f || h > medH * 1.85f) {
                    large.add(seg)
                } else {
                    small.add(seg)
                }
            }
            if (small.size < 128 || large.size !in 2..20) return null

            val matrixBounds = RectF()
            for (seg in small) {
                if (matrixBounds.isEmpty) matrixBounds.set(seg.bounds) else matrixBounds.union(seg.bounds)
            }
            if (matrixBounds.isEmpty) return null

            val topIcons = ArrayList<LcdSegment>(8)
            val bottomIcons = ArrayList<LcdSegment>(8)
            val extraMatrix = ArrayList<LcdSegment>()
            for (seg in large) {
                val cy = seg.bounds.centerY()
                when {
                    cy < matrixBounds.top -> topIcons.add(seg)
                    cy > matrixBounds.bottom -> bottomIcons.add(seg)
                    else -> {
                        extraMatrix.add(seg)
                        matrixBounds.union(seg.bounds)
                    }
                }
            }
            if (topIcons.isEmpty() && bottomIcons.isEmpty()) return null

            topIcons.sortBy { it.bounds.centerX() }
            bottomIcons.sortBy { it.bounds.centerX() }
            val matrixSegs = if (extraMatrix.isEmpty()) small else small + extraMatrix
            return CircularLcdLayout(
                matrixSegments = matrixSegs,
                matrixBounds = matrixBounds,
                topIcons = topIcons,
                bottomIcons = bottomIcons
            )
        }

        private fun collectShapesById(
            factory: XmlPullParserFactory,
            xml: String
        ): Map<String, Pair<String, Map<String, String>>> {
            val out = HashMap<String, Pair<String, Map<String, String>>>(64)
            runCatching {
                val p = factory.newPullParser()
                p.setInput(StringReader(xml))
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG) {
                        val tag = p.name
                        if (tag in SHAPE_TAGS) {
                            val id = p.getAttributeValue(null, "id")
                            if (!id.isNullOrBlank()) {
                                val a = LinkedHashMap<String, String>(p.attributeCount)
                                for (i in 0 until p.attributeCount) {
                                    a[p.getAttributeName(i)] = p.getAttributeValue(i)
                                }
                                out[id] = tag to a
                            }
                        }
                    }
                    ev = p.next()
                }
            }
            return out
        }

        private val SHAPE_TAGS = setOf("path", "rect", "circle", "ellipse", "polygon", "polyline", "line")

        /**
         * Returns true when an SVG path string encodes a single closed axis-aligned rectangle
         * (e.g. "M182.4 362.5H172.4V372.5H182.4V362.5Z"), allowing GPU drawRect() fast-path.
         */
        internal fun isAxisAlignedRectPathData(d: String?): Boolean {
            if (d.isNullOrBlank() || d.length > 96) return false
            var mCount = 0
            var hCount = 0
            var vCount = 0
            var zCount = 0
            for (i in d.indices) {
                val c = d[i]
                when (c) {
                    'M', 'm' -> {
                        mCount++
                        if (mCount > 1) return false
                    }
                    'H', 'h' -> {
                        hCount++
                        if (hCount > 2) return false
                    }
                    'V', 'v' -> {
                        vCount++
                        if (vCount > 2) return false
                    }
                    'Z', 'z' -> zCount++
                    in '0'..'9', '.', '-', '+', ' ', ',', '\t', '\n', '\r' -> {}
                    else -> return false
                }
            }
            return mCount == 1 && zCount >= 1 && (hCount + vCount) in 3..4 && hCount in 1..2 && vCount in 1..2
        }

        private fun buildShapePath(tag: String, attrs: Map<String, String>, matrix: Matrix): Path? {
            val path = when (tag) {
                "path" -> {
                    val d = attrs["d"] ?: return null
                    runCatching { PathParser.createPathFromPathData(d) }.getOrNull() ?: return null
                }
                "rect" -> {
                    val x = attrs["x"]?.toFloatOrNull() ?: 0f
                    val y = attrs["y"]?.toFloatOrNull() ?: 0f
                    val w = attrs["width"]?.toFloatOrNull() ?: return null
                    val h = attrs["height"]?.toFloatOrNull() ?: return null
                    val rx = attrs["rx"]?.toFloatOrNull() ?: attrs["ry"]?.toFloatOrNull() ?: 0f
                    val ry = attrs["ry"]?.toFloatOrNull() ?: rx
                    Path().apply {
                        if (rx > 0f || ry > 0f) {
                            addRoundRect(RectF(x, y, x + w, y + h), rx, ry, Path.Direction.CW)
                        } else {
                            addRect(x, y, x + w, y + h, Path.Direction.CW)
                        }
                    }
                }
                "circle" -> {
                    val cx = attrs["cx"]?.toFloatOrNull() ?: 0f
                    val cy = attrs["cy"]?.toFloatOrNull() ?: 0f
                    val r = attrs["r"]?.toFloatOrNull() ?: return null
                    Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
                }
                "ellipse" -> {
                    val cx = attrs["cx"]?.toFloatOrNull() ?: 0f
                    val cy = attrs["cy"]?.toFloatOrNull() ?: 0f
                    val rx = attrs["rx"]?.toFloatOrNull() ?: return null
                    val ry = attrs["ry"]?.toFloatOrNull() ?: return null
                    Path().apply { addOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), Path.Direction.CW) }
                }
                "polygon", "polyline" -> {
                    val pts = attrs["points"]?.trim()?.split(Regex("[\\s,]+"))
                        ?.mapNotNull { it.toFloatOrNull() } ?: return null
                    if (pts.size < 4) return null
                    Path().apply {
                        moveTo(pts[0], pts[1])
                        var i = 2
                        while (i + 1 < pts.size) {
                            lineTo(pts[i], pts[i + 1])
                            i += 2
                        }
                        if (tag == "polygon") close()
                    }
                }
                "line" -> {
                    val x1 = attrs["x1"]?.toFloatOrNull() ?: 0f
                    val y1 = attrs["y1"]?.toFloatOrNull() ?: 0f
                    val x2 = attrs["x2"]?.toFloatOrNull() ?: 0f
                    val y2 = attrs["y2"]?.toFloatOrNull() ?: 0f
                    Path().apply {
                        moveTo(x1, y1)
                        lineTo(x2, y2)
                    }
                }
                else -> return null
            }

            if (attrs["fill-rule"] == "evenodd") {
                path.fillType = Path.FillType.EVEN_ODD
            }
            if (!matrix.isIdentity) {
                path.transform(matrix)
            }
            return path
        }

        private val TRANSFORM_REGEX = Regex("([a-zA-Z]+)\\s*\\(([^)]*)\\)")

        private fun parseTransform(transformStr: String): Matrix {
            val result = Matrix()
            for (match in TRANSFORM_REGEX.findAll(transformStr)) {
                val fn = match.groupValues[1].lowercase()
                val args = match.groupValues[2].trim()
                    .split(Regex("[\\s,]+"))
                    .mapNotNull { it.toFloatOrNull() }
                val m = Matrix()
                when (fn) {
                    "translate" -> {
                        val tx = args.getOrElse(0) { 0f }
                        val ty = args.getOrElse(1) { 0f }
                        m.setTranslate(tx, ty)
                    }
                    "scale" -> {
                        val sx = args.getOrElse(0) { 1f }
                        val sy = args.getOrElse(1) { sx }
                        m.setScale(sx, sy)
                    }
                    "rotate" -> {
                        val deg = args.getOrElse(0) { 0f }
                        if (args.size >= 3) {
                            m.setRotate(deg, args[1], args[2])
                        } else {
                            m.setRotate(deg)
                        }
                    }
                    "matrix" -> {
                        if (args.size == 6) {
                            m.setValues(
                                floatArrayOf(
                                    args[0], args[2], args[4],
                                    args[1], args[3], args[5],
                                    0f, 0f, 1f
                                )
                            )
                        }
                    }
                }
                result.preConcat(m)
            }
            return result
        }

        private fun buildAttrString(attrs: Map<String, String>): String {
            if (attrs.isEmpty()) return ""
            val sb = StringBuilder()
            for ((k, v) in attrs) {
                sb.append(' ').append(k).append("=\"").append(escapeXmlAttr(v)).append('"')
            }
            return sb.toString()
        }

        private fun escapeXmlAttr(value: String): String = value
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

        private fun escapeXmlText(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }
}

/**
 * Updates LCD segment opacities from raw VRAM bytes using authentic liquid-crystal motion blur.
 * Returns true if at least one segment opacity changed (allowing callers to skip idle redraws).
 */
fun BrickSvgScene.updateVramOpacities(vram: ByteArray, motionBlur: Float): Boolean {
    val clampedBlur = motionBlur.coerceIn(0f, 0.94f)
    val step = (1f - clampedBlur) * (1f - clampedBlur)
    val ramSize = vram.size
    var changed = false
    for (seg in segments) {
        val target = if (seg.ramByte < ramSize) {
            ((vram[seg.ramByte].toInt() ushr seg.ramBit) and 1).toFloat()
        } else {
            0f
        }
        val cur = seg.currentOpacity
        if (cur != target) {
            val delta = max(-step, min(step, target - cur))
            val next = (cur + delta).coerceIn(0f, 1f)
            if (next != cur) {
                seg.currentOpacity = next
                changed = true
            }
        }
    }
    return changed
}
