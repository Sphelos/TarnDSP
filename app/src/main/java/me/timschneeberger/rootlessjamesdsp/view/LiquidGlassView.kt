package me.timschneeberger.rootlessjamesdsp.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import java.lang.ref.WeakReference
import kotlin.math.max
import kotlin.math.min

/**
 * Floating Liquid Glass capsule with real-time GPU backdrop blur (API 31+ RenderNode + RenderEffect),
 * translucent theme-tinted frosted fill, top specular sheen, and refractive bezel rim.
 *
 * Refreshes strictly on scroll / layout / explicit invalidation so idle GPU usage stays 0%.
 */
class LiquidGlassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private var backdropRef: WeakReference<View>? = null
    private var windowBgProvider: (() -> Drawable?)? = null
    private var listenersAttached = false
    private var isCapturing = false

    private val density = resources.displayMetrics.density
    private val blurScale = 0.5f
    private val blurRadiusPx = 20f * density

    private val blurNode: RenderNode? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        RenderNode("LiquidGlassBlur").apply {
            setRenderEffect(
                RenderEffect.createBlurEffect(
                    blurRadiusPx * blurScale,
                    blurRadiusPx * blurScale,
                    Shader.TileMode.CLAMP,
                )
            )
        }
    } else null

    private val pillRect = RectF()
    private val strokeRect = RectF()
    private val myLoc = IntArray(2)
    private val backdropLoc = IntArray(2)
    private val rootWindowLoc = IntArray(2)
    private var locationsValid = false
    private var backdropDirty = true
    private var lastScrollX = Int.MIN_VALUE
    private var lastScrollY = Int.MIN_VALUE
    private var lastWidth = -1
    private var lastHeight = -1
    private var lastTranslationX = Float.NaN
    private var lastTranslationY = Float.NaN
    private var lastBgIdentity = 0

    /** Optional fixed corner radius in pixels; < 0 uses full stadium pill (min(w, h) / 2). */
    var customCornerRadiusPx: Float = -1f
        set(value) {
            field = value
            updateShape(width, height)
            invalidate()
        }

    /** Optional theme-resolved hairline color for a specific glass surface. */
    var outlineColorOverride: Int? = null
        set(value) {
            field = value
            if (value == null) {
                lastGradientHeight = -1
            }
            invalidate()
        }

    /** Optional outline width in pixels. */
    var outlineWidthPxOverride: Float? = null
        set(value) {
            field = value?.coerceAtLeast(0f)
            rimPaint.strokeWidth = field ?: (1.25f * density)
            updateShape(width, height)
            invalidate()
        }

    private fun resolveRadius(w: Int, h: Int): Float =
        if (customCornerRadiusPx >= 0f) min(customCornerRadiusPx, min(w, h) * 0.5f)
        else min(w, h) * 0.5f

    private val baseFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }

    private var isDarkSurface = true
    private var lastGradientHeight = -1

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        if (visibility == View.VISIBLE && alpha > 0.01f) {
            backdropDirty = true
            invalidate()
        }
    }

    private val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        if (visibility == View.VISIBLE && alpha > 0.01f) {
            locationsValid = false
            backdropDirty = true
            invalidate()
        }
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = resolveRadius(view.width, view.height)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        resolveThemePaints()
    }

    private fun resolveThemePaints() {
        val surface = context.resolveColorAttribute(com.google.android.material.R.attr.colorSurface)
        val primary = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val bg = context.resolveColorAttribute(android.R.attr.colorBackground)
        isDarkSurface = ColorUtils.calculateLuminance(bg) < 0.35

        // Harmonize glass tint with active theme palette while letting blurred dials shine through
        val hasLiveBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val tintedBase = ColorUtils.blendARGB(surface, primary, if (isDarkSurface) 0.09f else 0.05f)
        val baseAlpha = when {
            isDarkSurface && hasLiveBlur -> 0x7A // ~48% frosted dark glass
            isDarkSurface -> 0xCC                // ~80% API 29-30 fallback
            hasLiveBlur -> 0x9E                  // ~62% frosted light glass
            else -> 0xD9                         // ~85% API 29-30 fallback
        }
        baseFillPaint.color = ColorUtils.setAlphaComponent(tintedBase, baseAlpha)
        lastGradientHeight = -1
    }

    private fun updateGradientsIfNeeded(h: Int) {
        if (h <= 0 || h == lastGradientHeight) return
        lastGradientHeight = h

        val primary = context.resolveColorAttribute(com.google.android.material.R.attr.colorPrimary)
        val highlight = ColorUtils.blendARGB(Color.WHITE, primary, if (isDarkSurface) 0.12f else 0.06f)

        // Internal top specular sheen + subtle bottom refractive bounce
        val sheenTop = ColorUtils.setAlphaComponent(highlight, if (isDarkSurface) 0x24 else 0x7A)
        val sheenMid = Color.TRANSPARENT
        val sheenBot = ColorUtils.setAlphaComponent(highlight, if (isDarkSurface) 0x10 else 0x33)
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(sheenTop, sheenMid, sheenMid, sheenBot),
            floatArrayOf(0f, 0.42f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )

        // Crisp refractive liquid-glass rim (brightest along top arc, delicate along sides & bottom)
        val rimTop = ColorUtils.setAlphaComponent(highlight, if (isDarkSurface) 0x6E else 0xD8)
        val rimMid = ColorUtils.setAlphaComponent(highlight, if (isDarkSurface) 0x22 else 0x55)
        val rimBot = ColorUtils.setAlphaComponent(highlight, if (isDarkSurface) 0x3C else 0x88)
        rimPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(rimTop, rimMid, rimBot),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    /**
     * Attaches the sibling content container whose scrolled cards & dials should refract live
     * behind this glass capsule, along with the stationary Activity window background drawable.
     */
    fun attachBackdrop(contentView: View, windowBackground: () -> Drawable?) {
        detachBackdropListeners()
        backdropRef = WeakReference(contentView)
        windowBgProvider = windowBackground
        locationsValid = false
        backdropDirty = true
        if (isAttachedToWindow) {
            attachBackdropListeners()
        }
        invalidate()
    }

    fun refreshBackdrop() {
        locationsValid = false
        backdropDirty = true
        if (visibility == View.VISIBLE) {
            invalidate()
        }
    }

    private fun attachBackdropListeners() {
        if (listenersAttached) return
        val v = backdropRef?.get() ?: return
        val vto = v.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnScrollChangedListener(scrollListener)
            vto.addOnGlobalLayoutListener(globalLayoutListener)
            listenersAttached = true
        }
    }

    private fun detachBackdropListeners() {
        if (!listenersAttached) return
        val v = backdropRef?.get()
        val vto = v?.viewTreeObserver
        if (vto != null && vto.isAlive) {
            vto.removeOnScrollChangedListener(scrollListener)
            vto.removeOnGlobalLayoutListener(globalLayoutListener)
        }
        listenersAttached = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        locationsValid = false
        backdropDirty = true
        resolveThemePaints()
        attachBackdropListeners()
    }

    override fun onDetachedFromWindow() {
        detachBackdropListeners()
        locationsValid = false
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE && this.visibility == View.VISIBLE) {
            locationsValid = false
            backdropDirty = true
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) {
            locationsValid = false
            backdropDirty = true
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        locationsValid = false
        backdropDirty = true
        updateShape(w, h)
    }

    private fun updateShape(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        pillRect.set(0f, 0f, w.toFloat(), h.toFloat())
        val strokeWidth = outlineWidthPxOverride ?: rimPaint.strokeWidth
        val inset = strokeWidth * 0.5f
        strokeRect.set(inset, inset, w - inset, h - inset)
        updateGradientsIfNeeded(h)
        invalidateOutline()
    }

    override fun onDraw(canvas: Canvas) {
        if (isCapturing || width <= 0 || height <= 0) return

        val radius = resolveRadius(width, height)
        updateGradientsIfNeeded(height)

        // 1. Live GPU frosted backdrop blur (API 31+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            blurNode != null &&
            canvas.isHardwareAccelerated
        ) {
            val content = backdropRef?.get()
            if (content != null && content.isAttachedToWindow) {
                isCapturing = true
                try {
                    val curScrollX = content.scrollX
                    val curScrollY = content.scrollY
                    val curTx = translationX
                    val curTy = translationY
                    val curBg = windowBgProvider?.invoke()
                    val curBgIdentity = System.identityHashCode(curBg)

                    val needsRecord = backdropDirty ||
                        !locationsValid ||
                        !blurNode.hasDisplayList() ||
                        width != lastWidth ||
                        height != lastHeight ||
                        curScrollX != lastScrollX ||
                        curScrollY != lastScrollY ||
                        curTx != lastTranslationX ||
                        curTy != lastTranslationY ||
                        curBgIdentity != lastBgIdentity

                    if (needsRecord) {
                        if (!locationsValid) {
                            getLocationOnScreen(myLoc)
                            content.getLocationOnScreen(backdropLoc)
                            content.rootView.getLocationOnScreen(rootWindowLoc)
                            locationsValid = true
                        } else if (curTx != lastTranslationX || curTy != lastTranslationY) {
                            getLocationOnScreen(myLoc)
                        }

                        val scaledW = max(1, (width * blurScale).toInt())
                        val scaledH = max(1, (height * blurScale).toInt())
                        blurNode.setPosition(0, 0, scaledW, scaledH)

                        val rec = blurNode.beginRecording(scaledW, scaledH)
                        try {
                            rec.scale(blurScale, blurScale)
                            rec.clipRect(0f, 0f, width.toFloat(), height.toFloat())

                            // Draw the stationary window background aligned pixel-for-pixel in screen space
                            curBg?.let { bg ->
                                rec.save()
                                rec.translate(
                                    (rootWindowLoc[0] - myLoc[0]).toFloat(),
                                    (rootWindowLoc[1] - myLoc[1]).toFloat(),
                                )
                                bg.draw(rec)
                                rec.restore()
                            }

                            // Draw the scrolling DSP cards / dials underneath the glass surface
                            rec.save()
                            rec.translate(
                                (backdropLoc[0] - myLoc[0]).toFloat(),
                                (backdropLoc[1] - myLoc[1]).toFloat(),
                            )
                            content.draw(rec)
                            rec.restore()
                        } finally {
                            blurNode.endRecording()
                        }

                        lastWidth = width
                        lastHeight = height
                        lastScrollX = curScrollX
                        lastScrollY = curScrollY
                        lastTranslationX = curTx
                        lastTranslationY = curTy
                        lastBgIdentity = curBgIdentity
                        backdropDirty = false
                    }

                    // Relies on clipToOutline + ViewOutlineProvider (API 31+) to clip to capsule shape
                    canvas.save()
                    canvas.scale(1f / blurScale, 1f / blurScale)
                    canvas.drawRenderNode(blurNode)
                    canvas.restore()
                } catch (_: Throwable) {
                    // Fall back cleanly to translucent glass layers
                } finally {
                    isCapturing = false
                }
            }
        }

        // 2. Translucent theme-tinted glass body
        canvas.drawRoundRect(pillRect, radius, radius, baseFillPaint)

        // 3. Top specular sheen + subtle bottom refractive bounce
        canvas.drawRoundRect(pillRect, radius, radius, sheenPaint)

        // 4. Crisp 1.25dp refractive glass rim
        if (outlineColorOverride != null) {
            rimPaint.shader = null
            rimPaint.color = outlineColorOverride!!
            rimPaint.strokeWidth = outlineWidthPxOverride ?: rimPaint.strokeWidth
        }
        val strokeRadius = max(0f, radius - rimPaint.strokeWidth * 0.5f)
        canvas.drawRoundRect(strokeRect, strokeRadius, strokeRadius, rimPaint)
    }
}
