package com.drdisagree.iconify.xposed.modules.statusbar

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import com.drdisagree.iconify.data.common.Const.SYSTEMUI_PACKAGE
import com.drdisagree.iconify.data.common.Preferences.ICONIFY_LS_BATTERY_ICON_TAG
import com.drdisagree.iconify.data.common.Preferences.ICONIFY_SB_BATTERY_ICON_TAG
import com.drdisagree.iconify.xposed.core.hook.hookMethod
import com.drdisagree.iconify.xposed.core.hook.intercept
import com.drdisagree.iconify.xposed.core.hook.runAfter
import com.drdisagree.iconify.xposed.core.hook.runBefore
import com.drdisagree.iconify.xposed.core.layout.hookLayout
import com.drdisagree.iconify.xposed.core.reflect.findClass
import com.drdisagree.iconify.xposed.core.resources.ResourceHookManager
import com.drdisagree.iconify.xposed.modules.extras.utils.misc.ViewHelper.toPx
import com.drdisagree.iconify.xposed.modules.statusbar.batterystyles.BatteryDrawable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Nothing OS status bar adaptations extracted from [StatusbarMisc] to keep upstream merges clean.
 *
 * Uses a zero-allocation, pre-cached optical-bounds layout engine:
 * - Each unique Drawable is scanned at most ONCE into a reusable 128x64 buffer and cached.
 * - All reflection Field/Method handles and per-View metadata are pre-resolved once (no string
 *   key building, boxing, or synchronized WeakHashMap locks during measure/layout passes).
 * - StatusIconContainer.onMeasure and calculateIconTranslations share the exact same optical math
 *   before applyIconStates() runs, preventing ViewState ObjectAnimators from drifting icons.
 */
@SuppressLint("DiscouragedApi")
internal object NothingStatusbarHelper {

    private const val DIAG_TAG = "IconifySBLayout"
    private const val PROBE_MAX_W = 128
    private const val PROBE_MAX_H = 64
    private const val ALPHA_INK_THRESHOLD = 16
    private const val MAX_SILHOUETTE_CACHE = 256
    private const val MAX_BADGE_SOLVE_CACHE = 128
    private const val MOBILE_BADGE_SCALE = 0.66f
    private val sentinelMissingMethod: Method by lazy(LazyThreadSafetyMode.NONE) {
        Any::class.java.getDeclaredMethod("hashCode")
    }

    private class GlyphSilhouette(
        val width: Int,
        val height: Int,
        val inkLeft: Int,
        val inkRight: Int,
        val leftByRow: ShortArray,
        val rightByRow: ShortArray
    )

    private class ViewMeta {
        var slot: String? = null
        var isSbContainer: Byte = -1 // -1 unknown, 0 false, 1 true
        var unclipped: Boolean = false
        var sysRowGuard: Boolean = false
        var dotListenerInstalled: Boolean = false
        var lastOptSpan: Long = 0L
        var badgeDrawSig: Long = 0L
        var badgeDrawW: Int = 0
        var badgeRawW: Int = 0
        var diagHash: Int = 0
        var diagLastMs: Long = 0L
        var statusIconsRef: ViewGroup? = null
    }

    private val viewMetaMap = WeakHashMap<View, ViewMeta>(64)
    private val innerViewMethodCache = IdentityHashMap<Class<*>, Method>(16)
    private val slotMethodCache = IdentityHashMap<Class<*>, Method>(16)
    private val iconVisStateMethodCache = IdentityHashMap<Class<*>, Method>(16)

    private val probeBitmap: Bitmap by lazy(LazyThreadSafetyMode.NONE) {
        Bitmap.createBitmap(PROBE_MAX_W, PROBE_MAX_H, Bitmap.Config.ARGB_8888)
    }
    private val probeCanvas: Canvas by lazy(LazyThreadSafetyMode.NONE) {
        Canvas(probeBitmap)
    }
    private val probePixels: IntArray by lazy(LazyThreadSafetyMode.NONE) {
        IntArray(PROBE_MAX_W * PROBE_MAX_H)
    }
    private val silhouetteCache = HashMap<Long, GlyphSilhouette>(64)
    private val badgeOriginCache = HashMap<Long, Int>(32)
    private var syncSiblingsBridge: ((ViewGroup, ViewGroup, Boolean) -> Boolean)? = null

    private fun metaOf(view: View): ViewMeta =
        viewMetaMap[view] ?: ViewMeta().also { viewMetaMap[view] = it }

    private fun findFieldFast(cls: Class<*>?, name: String): Field? {
        var cur = cls
        while (cur != null) {
            try {
                return cur.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                cur = cur.superclass
            }
        }
        return null
    }

    private fun findMethodFast(cls: Class<*>?, name: String, vararg params: Class<*>): Method? {
        var cur = cls
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    // Packed Long helpers: [boxW: 16b | (inkL+32768): 16b | (inkR+32768): 16b] -> zero allocations
    private fun packSpan(boxW: Int, inkL: Int, inkR: Int): Long {
        val b = boxW.coerceIn(0, 0xFFFF).toLong()
        val l = (inkL + 32768).coerceIn(0, 0xFFFF).toLong()
        val r = (inkR + 32768).coerceIn(0, 0xFFFF).toLong()
        return (b shl 32) or (l shl 16) or r
    }

    private fun spanBoxW(packed: Long): Int = ((packed ushr 32) and 0xFFFFL).toInt()
    private fun spanInkL(packed: Long): Int = ((packed ushr 16) and 0xFFFFL).toInt() - 32768
    private fun spanInkR(packed: Long): Int = (packed and 0xFFFFL).toInt() - 32768
    private fun spanOptW(packed: Long): Int = (spanInkR(packed) - spanInkL(packed)).coerceAtLeast(1)

    private fun packPair(a: Int, b: Int): Long =
        (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

    private fun pairFirst(packed: Long): Int = (packed shr 32).toInt()
    private fun pairSecond(packed: Long): Int = packed.toInt()

    fun install(
        context: Context,
        isDualStatusbarEnabled: () -> Boolean,
        getClockPosition: () -> Int,
        getPhoneStatusBarView: () -> ViewGroup?,
        getClockView: () -> TextView?
    ) {
        installContentExtAndClockPaddingHooks(
            context = context,
            isDualStatusbarEnabled = isDualStatusbarEnabled,
            getClockPosition = getClockPosition
        )
        installSpacingAndPrivacyDotHooks(
            context = context,
            isDualStatusbarEnabled = isDualStatusbarEnabled,
            getClockPosition = getClockPosition,
            getPhoneStatusBarView = getPhoneStatusBarView,
            getClockView = getClockView
        )
    }

    private fun scanDrawable(
        drawable: Drawable?,
        res: Resources,
        targetW: Int,
        targetH: Int
    ): GlyphSilhouette? {
        if (drawable == null || targetW <= 0 || targetH <= 0) return null
        if (Looper.myLooper() != Looper.getMainLooper()) return null

        val w = targetW.coerceIn(1, PROBE_MAX_W)
        val h = targetH.coerceIn(1, PROBE_MAX_H)
        val cs = drawable.constantState
        val isLiveBounded = drawable.bounds.width() > 0 && drawable.bounds.height() > 0
        val idHash = when {
            cs != null -> System.identityHashCode(cs)
            isLiveBounded -> System.identityHashCode(drawable)
            else -> drawable.javaClass.name.hashCode()
        }
        val extraSalt = if (drawable is BatteryDrawable) {
            drawable.javaClass.name.hashCode()
        } else {
            drawable.level
        }
        val key = (idHash.toLong() shl 32) xor
            ((extraSalt.toLong() and 0xFFFFL) shl 16) xor
            ((w.toLong() shl 8) or h.toLong())

        silhouetteCache[key]?.let { return it }

        val clsName = drawable.javaClass.simpleName
        val preferLiveDraw = clsName == "NTSignalDrawable" ||
            clsName == "SignalDrawable" ||
            drawable is BatteryDrawable

        val drawnOk = runCatching {
            val saveCount = probeCanvas.save()
            try {
                probeCanvas.clipRect(0, 0, w, h)
                probeCanvas.drawColor(0, PorterDuff.Mode.CLEAR)
                var rendered = false

                if (preferLiveDraw && isLiveBounded) {
                    val b = drawable.bounds
                    probeCanvas.scale(w / b.width().toFloat(), h / b.height().toFloat())
                    probeCanvas.translate(-b.left.toFloat(), -b.top.toFloat())
                    drawable.draw(probeCanvas)
                    rendered = true
                } else if (cs != null) {
                    val clone = cs.newDrawable(res).mutate()
                    if (drawable.isStateful) clone.state = drawable.state
                    clone.level = drawable.level
                    clone.setBounds(0, 0, w, h)
                    clone.draw(probeCanvas)
                    rendered = true
                } else if (drawable is DrawableWrapper) {
                    val inner = drawable.drawable
                    val innerCs = inner?.constantState
                    if (innerCs != null) {
                        val clone = innerCs.newDrawable(res).mutate()
                        if (inner.isStateful) clone.state = inner.state
                        clone.level = inner.level
                        clone.setBounds(0, 0, w, h)
                        clone.draw(probeCanvas)
                        rendered = true
                    }
                } else if (isLiveBounded) {
                    val b = drawable.bounds
                    probeCanvas.scale(w / b.width().toFloat(), h / b.height().toFloat())
                    probeCanvas.translate(-b.left.toFloat(), -b.top.toFloat())
                    drawable.draw(probeCanvas)
                    rendered = true
                }

                rendered
            } finally {
                probeCanvas.restoreToCount(saveCount)
            }
        }.getOrDefault(false)

        if (!drawnOk) return null

        probeBitmap.getPixels(probePixels, 0, w, 0, 0, w, h)
        val leftByRow = ShortArray(h) { Short.MAX_VALUE }
        val rightByRow = ShortArray(h) { -1 }
        var minX = w
        var maxX = -1

        var rowOffset = 0
        for (y in 0 until h) {
            var rowMin = w
            var rowMax = -1
            for (x in 0 until w) {
                val alpha = probePixels[rowOffset + x] ushr 24
                if (alpha >= ALPHA_INK_THRESHOLD) {
                    if (x < rowMin) rowMin = x
                    rowMax = x
                }
            }
            if (rowMax >= rowMin) {
                leftByRow[y] = rowMin.toShort()
                rightByRow[y] = rowMax.toShort()
                if (rowMin < minX) minX = rowMin
                if (rowMax > maxX) maxX = rowMax
            }
            rowOffset += w
        }

        if (maxX < minX) return null

        val sil = GlyphSilhouette(
            width = w,
            height = h,
            inkLeft = minX,
            inkRight = maxX + 1,
            leftByRow = leftByRow,
            rightByRow = rightByRow
        )
        if (cs != null || isLiveBounded) {
            if (silhouetteCache.size >= MAX_SILHOUETTE_CACHE) silhouetteCache.clear()
            silhouetteCache[key] = sil
        }
        return sil
    }

    private fun solveMobileBadgeOriginX(
        badgeSil: GlyphSilhouette,
        sigSil: GlyphSilhouette,
        rowOffsetInSignal: Int,
        clearancePx: Float,
        minLeftProtrusionPx: Int
    ): Int {
        val key = (System.identityHashCode(badgeSil).toLong() shl 32) xor
            (System.identityHashCode(sigSil).toLong() and 0xFFFFFFFFL) xor
            (rowOffsetInSignal.toLong() shl 16) xor
            (clearancePx * 10f).roundToInt().toLong()
        badgeOriginCache[key]?.let { return it }

        val dSq = clearancePx * clearancePx
        val searchRadius = ceil(clearancePx).toInt()
        var maxOriginX = Float.POSITIVE_INFINITY

        for (y1 in 0 until badgeSil.height) {
            val br = badgeSil.rightByRow[y1].toInt()
            if (br < 0) continue
            val sy1 = y1 + rowOffsetInSignal
            val syStart = max(0, sy1 - searchRadius)
            val syEnd = min(sigSil.height - 1, sy1 + searchRadius)
            for (sy2 in syStart..syEnd) {
                val sl = sigSil.leftByRow[sy2].toInt()
                if (sl >= Short.MAX_VALUE.toInt()) continue
                val dy = (sy1 - sy2).toFloat()
                val rem = dSq - dy * dy
                if (rem > 0f) {
                    val allowedOrigin = sl.toFloat() - (br + 1).toFloat() - sqrt(rem)
                    if (allowedOrigin < maxOriginX) maxOriginX = allowedOrigin
                }
            }
        }

        val fallbackOrigin = (sigSil.inkLeft - badgeSil.inkRight - clearancePx).roundToInt()
        var originX = if (maxOriginX.isFinite()) maxOriginX.roundToInt() else fallbackOrigin

        val maxProtrudingOrigin = sigSil.inkLeft - minLeftProtrusionPx - badgeSil.inkLeft
        if (originX > maxProtrudingOrigin) originX = maxProtrudingOrigin

        val maxRightBoundOrigin = sigSil.inkRight - minLeftProtrusionPx - badgeSil.inkRight
        if (originX > maxRightBoundOrigin) originX = maxRightBoundOrigin

        if (badgeOriginCache.size >= MAX_BADGE_SOLVE_CACHE) badgeOriginCache.clear()
        badgeOriginCache[key] = originX
        return originX
    }

    private fun setMarginsInPlace(view: View, parentLayoutDir: Int, startPx: Int, endPx: Int): Boolean {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return false
        val expectedLeft = if (parentLayoutDir == View.LAYOUT_DIRECTION_RTL) endPx else startPx
        val expectedRight = if (parentLayoutDir == View.LAYOUT_DIRECTION_RTL) startPx else endPx
        if (lp.marginStart == startPx &&
            lp.marginEnd == endPx &&
            lp.leftMargin == expectedLeft &&
            lp.rightMargin == expectedRight
        ) {
            return false
        }
        lp.marginStart = startPx
        lp.marginEnd = endPx
        lp.leftMargin = expectedLeft
        lp.rightMargin = expectedRight
        lp.resolveLayoutDirection(parentLayoutDir)
        return true
    }

    private fun installContentExtAndClockPaddingHooks(
        context: Context,
        isDualStatusbarEnabled: () -> Boolean,
        getClockPosition: () -> Int
    ) {
        val sysRes = context.resources
        val clockId = sysRes.getIdentifier("clock", "id", context.packageName)
        val systemIconsId = sysRes.getIdentifier("system_icons", "id", SYSTEMUI_PACKAGE)
        val statusIconsId = sysRes.getIdentifier("statusIcons", "id", SYSTEMUI_PACKAGE)
        val leftMinWidthPx = context.toPx(48)
        val rightMinExtraPx = context.toPx(4)
        val rightClockPadEndPx = context.toPx(2)

        val contentExtClass = findClass(
            "com.nothing.systemui.statusbar.widgets.NTStatusBarContentExt",
            suppressError = true
        )
        val mLeftField = findFieldFast(contentExtClass, "mLeft")
        val mRightField = findFieldFast(contentExtClass, "mRight")
        val mSpaceField = findFieldFast(contentExtClass, "mSpace")

        contentExtClass?.apply {
            hookMethod("getLeftSideMinWidth")
                .suppressError()
                .intercept { chain ->
                    if (!isDualStatusbarEnabled() && getClockPosition() != 0) {
                        leftMinWidthPx
                    } else {
                        chain.proceed()
                    }
                }

            hookMethod("getRightSideMinWidth")
                .suppressError()
                .intercept { chain ->
                    val baseMin = (chain.proceed() as? Int) ?: 0
                    if (!isDualStatusbarEnabled() && getClockPosition() == 2) {
                        val rightView = chain.thisObject?.let { mRightField?.get(it) as? View }
                        val measuredW = rightView?.measuredWidth ?: 0
                        if (measuredW > 0) maxOf(baseMin, measuredW + rightMinExtraPx) else baseMin
                    } else {
                        baseMin
                    }
                }

            hookMethod("onMeasure")
                .suppressError()
                .runAfter { chain, _ ->
                    if (!isDualStatusbarEnabled() && getClockPosition() == 2) {
                        runCatching {
                            val ext = chain.thisObject as? ViewGroup ?: return@runCatching
                            val rightView = mRightField?.get(ext) as? View ?: return@runCatching
                            val leftView = mLeftField?.get(ext) as? View
                            val spaceView = mSpaceField?.get(ext) as? View
                            val totalW = ext.measuredWidth - ext.paddingLeft - ext.paddingRight
                            val contentH = ext.measuredHeight - ext.paddingTop - ext.paddingBottom
                            if (totalW <= 0 || contentH <= 0) return@runCatching

                            val spaceW = if (spaceView != null && spaceView.visibility != View.GONE) {
                                spaceView.measuredWidth
                            } else {
                                0
                            }
                            if (rightView is ViewGroup) {
                                setMarginsInPlace(rightView, ext.layoutDirection, 0, 0)
                                for (i in 0 until rightView.childCount) {
                                    val inner = rightView.getChildAt(i) ?: continue
                                    setMarginsInPlace(inner, rightView.layoutDirection, 0, 0)
                                    if (inner is ViewGroup) {
                                        for (j in 0 until inner.childCount) {
                                            val c = inner.getChildAt(j) ?: continue
                                            if (c is Space) {
                                                setMarginsInPlace(c, inner.layoutDirection, 0, 0)
                                                if (c.visibility != View.GONE) c.visibility = View.GONE
                                                if (c.layoutParams?.width != 0) c.layoutParams?.width = 0
                                            } else if (c.javaClass.simpleName == "ComposeView") {
                                                setMarginsInPlace(c, inner.layoutDirection, 0, 0)
                                                if (c.visibility != View.GONE) c.visibility = View.GONE
                                            }
                                        }
                                        if (systemIconsId != 0 && inner.id == systemIconsId && statusIconsId != 0) {
                                            val innerMeta = metaOf(inner)
                                            val statusIcons = innerMeta.statusIconsRef
                                                ?.takeIf { it.parent === inner }
                                                ?: inner.findViewById<ViewGroup>(statusIconsId)?.also {
                                                    innerMeta.statusIconsRef = it
                                                }
                                            if (statusIcons != null) {
                                                val hasVis = statusIcons.visibility == View.VISIBLE &&
                                                    (statusIcons.measuredWidth > 0 || statusIcons.width > 0)
                                                syncSiblingsBridge?.invoke(inner, statusIcons, hasVis)
                                            }
                                        }
                                    }
                                }
                            }
                            val maxRightW = (totalW - spaceW).coerceAtLeast(0)

                            rightView.measure(
                                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                                View.MeasureSpec.makeMeasureSpec(contentH, View.MeasureSpec.EXACTLY)
                            )
                            val rawRightW = rightView.measuredWidth
                            val neededRightW = rawRightW.coerceAtMost(maxRightW)
                            val availLeftW = (totalW - neededRightW - spaceW).coerceAtLeast(0)

                            if (neededRightW != rawRightW) {
                                rightView.measure(
                                    View.MeasureSpec.makeMeasureSpec(neededRightW, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(contentH, View.MeasureSpec.EXACTLY)
                                )
                            }
                            leftView?.measure(
                                View.MeasureSpec.makeMeasureSpec(availLeftW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(contentH, View.MeasureSpec.EXACTLY)
                            )
                        }
                    }
                }
        }

        findClass("$SYSTEMUI_PACKAGE.statusbar.policy.Clock", suppressError = true)
            ?.apply {
                hookMethod("onDensityOrFontScaleChanged", "reloadDimens")
                    .suppressError()
                    .runAfter { chain, _ ->
                        if (!isDualStatusbarEnabled() && getClockPosition() == 2) {
                            val clock = chain.thisObject as? View ?: return@runAfter
                            val parentId = (clock.parent as? View)?.id ?: 0
                            if (clock.id == clockId &&
                                (systemIconsId == 0 || parentId == 0 || parentId == systemIconsId) &&
                                clock.background == null &&
                                (clock.paddingStart != 0 || clock.paddingEnd != rightClockPadEndPx)
                            ) {
                                clock.setPaddingRelative(0, 0, rightClockPadEndPx, 0)
                            }
                        }
                    }

                hookMethod("updateClock")
                    .suppressError()
                    .runAfter { chain, _ ->
                        if (!isDualStatusbarEnabled() && getClockPosition() == 2) {
                            runCatching {
                                val clock = chain.thisObject as? View ?: return@runCatching
                                val sysIcons = clock.parent as? ViewGroup ?: return@runCatching
                                if (systemIconsId != 0 && sysIcons.id == systemIconsId && statusIconsId != 0) {
                                    val sysMeta = metaOf(sysIcons)
                                    val statusIcons = sysMeta.statusIconsRef
                                        ?.takeIf { it.parent === sysIcons }
                                        ?: sysIcons.findViewById<ViewGroup>(statusIconsId)?.also {
                                            sysMeta.statusIconsRef = it
                                        }
                                        ?: return@runCatching
                                    val hasVis = statusIcons.visibility == View.VISIBLE &&
                                        (statusIcons.measuredWidth > 0 || statusIcons.width > 0)
                                    if (syncSiblingsBridge?.invoke(sysIcons, statusIcons, hasVis) == true) {
                                        sysIcons.requestLayout()
                                    }
                                }
                            }
                        }
                    }
            }
    }

    private fun installSpacingAndPrivacyDotHooks(
        context: Context,
        isDualStatusbarEnabled: () -> Boolean,
        getClockPosition: () -> Int,
        getPhoneStatusBarView: () -> ViewGroup?,
        getClockView: () -> TextView?
    ) {
        ResourceHookManager
            .hookDimen()
            .forPackageName(SYSTEMUI_PACKAGE)
            .addResource("status_bar_system_icon_spacing") { 4 }
            .addResource("status_bar_mobile_icon_spacing") { 4 }
            .addResource("status_bar_cast_icon_spacing") { 4 }
            .addResource("status_bar_icon_horizontal_margin") { 0 }
            .addResource("status_bar_bindable_icon_padding") { 0 }
            .addResource("status_bar_wifi_signal_spacer_width") { 0 }
            .addResource("status_bar_wifi_signal_horizontal_margin") { 0 }
            .addResource("status_bar_airplane_spacer_width") { 0 }
            .addResource("status_bar_mobile_container_margin_start") { 0 }
            .addResource("status_bar_mobile_container_margin_end") { 0 }
            .addResource("status_bar_mobile_type_container_margin_end") { 0 }
            .addResource("status_bar_icons_padding_start") { 0 }
            .addResource("status_bar_icons_padding_end") { 0 }
            .addResource("signal_cluster_battery_padding") { 0 }
            .addResource("signal_cluster_battery_padding_new") { 0 }
            .addResource("status_bar_battery_end_padding") { 0 }
            .apply()

        val sysRes = context.resources
        val systemIconsId = sysRes.getIdentifier("system_icons", "id", SYSTEMUI_PACKAGE)
        val statusIconsId = sysRes.getIdentifier("statusIcons", "id", SYSTEMUI_PACKAGE)
        val viewStateTagId = sysRes.getIdentifier("status_bar_view_state_tag", "id", SYSTEMUI_PACKAGE)
        val wifiGroupIdCached = sysRes.getIdentifier("wifi_group", "id", SYSTEMUI_PACKAGE)
        val wifiSignalIdCached = sysRes.getIdentifier("wifi_signal", "id", SYSTEMUI_PACKAGE)
        val mobileGroupIdCached = sysRes.getIdentifier("mobile_group", "id", SYSTEMUI_PACKAGE)
        val mobileSignalIdCached = sysRes.getIdentifier("mobile_signal", "id", SYSTEMUI_PACKAGE)
        val mobileTypeIdCached = sysRes.getIdentifier("mobile_type", "id", SYSTEMUI_PACKAGE)
        val mobileTypeContainerIdCached = sysRes.getIdentifier("mobile_type_container", "id", SYSTEMUI_PACKAGE)
        val bindableIconViewIdCached = sysRes.getIdentifier("icon_view", "id", SYSTEMUI_PACKAGE)
        val clockIdCached = sysRes.getIdentifier("clock", "id", context.packageName)
        val privacyDotIdCached = sysRes.getIdentifier("privacy_dot", "id", SYSTEMUI_PACKAGE)
        val signalSizeDimenId = sysRes.getIdentifier("status_bar_mobile_signal_size", "dimen", SYSTEMUI_PACKAGE)
        val sysIconSizeDimenId = sysRes.getIdentifier("status_bar_system_icon_size", "dimen", SYSTEMUI_PACKAGE)

        var density = sysRes.displayMetrics.density
        var iconGapPx = (density * 4.0f).roundToInt().coerceAtLeast(4)
        var badgeClearancePx = (density * 2.35f).coerceAtLeast(3f)
        var minBadgeProtrusionPx = context.toPx(2).coerceAtLeast(2)
        var badgeShiftUpPx = -context.toPx(3).toFloat()
        var defaultBatterySideMarginPx = context.toPx(2)
        var minClockGapPx = (density * 4.65f).roundToInt().coerceAtLeast(iconGapPx + 2)
        var rightClockPadEndPx = context.toPx(2)

        var dotExtraDownPx = context.toPx(2)
        var dotFallbackTopPx = context.toPx(6)
        var dotFallbackExtraStartPx = context.toPx(3)

        fun refreshDensityMetricsIfNeeded(res: Resources) {
            val curDensity = res.displayMetrics.density
            if (curDensity == density || curDensity <= 0f) return
            density = curDensity
            iconGapPx = (density * 4.0f).roundToInt().coerceAtLeast(4)
            badgeClearancePx = (density * 2.35f).coerceAtLeast(3f)
            minBadgeProtrusionPx = (density * 2f).roundToInt().coerceAtLeast(2)
            badgeShiftUpPx = -(density * 3f).roundToInt().toFloat()
            defaultBatterySideMarginPx = (density * 2f).roundToInt()
            minClockGapPx = (density * 4.65f).roundToInt().coerceAtLeast(iconGapPx + 2)
            rightClockPadEndPx = (density * 2f).roundToInt()
            dotExtraDownPx = (density * 2f).roundToInt()
            dotFallbackTopPx = (density * 6f).roundToInt()
            dotFallbackExtraStartPx = (density * 3f).roundToInt()
            silhouetteCache.clear()
            badgeOriginCache.clear()
        }

        val tmpLoc = IntArray(2)
        val tmpRect = Rect()
        val tmpRect2 = Rect()

        // Pre-resolve ALL reflection handles once at startup (zero string/map allocations in layout!)
        val setMeasuredDimensionMethod = findMethodFast(
            View::class.java,
            "setMeasuredDimension",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        )

        val sicClass = findClass("$SYSTEMUI_PACKAGE.statusbar.phone.StatusIconContainer", suppressError = true)
        val sicMeasureViewsField = findFieldFast(sicClass, "mMeasureViews")
        val sicLayoutStatesField = findFieldFast(sicClass, "mLayoutStates")
        val sicShouldRestrictField = findFieldFast(sicClass, "mShouldRestrictIcons")
        val sicMaxIconsField = findFieldFast(sicClass, "MAX_ICONS")
        val sicMaxDotsField = findFieldFast(sicClass, "MAX_DOTS")
        val sicStaticDotDiamField = findFieldFast(sicClass, "mStaticDotDiameter")
        val sicDotPaddingField = findFieldFast(sicClass, "mDotPadding")
        val sicIconDotFrameWField = findFieldFast(sicClass, "mIconDotFrameWidth")
        val sicUnderflowWField = findFieldFast(sicClass, "mUnderflowWidth")
        val sicUnderflowStartField = findFieldFast(sicClass, "mUnderflowStart")
        val sicNeedsUnderflowField = findFieldFast(sicClass, "mNeedsUnderflow")
        val sicDecidedExactlyField = findFieldFast(sicClass, "mUnderflowDecidedFromExactly")
        val sicNtNeedWField = findFieldFast(sicClass, "mNtNeedWidth")
        val sicIconSpacingField = findFieldFast(sicClass, "mIconSpacing")
        val sicMobileSpacingField = findFieldFast(sicClass, "mMobileIconSpacing")
        val sicCastSpacingField = findFieldFast(sicClass, "mCastIconSpacing")
        val sicGetShowHideCtrlMethod = findMethodFast(sicClass, "getNtShowHideController")
        val sicNtRawVisibleMethod = findMethodFast(sicClass, "ntRawVisible", View::class.java)

        val sicStateClass = findClass(
            "$SYSTEMUI_PACKAGE.statusbar.phone.StatusIconContainer\$StatusIconState",
            suppressError = true
        )
        val stateVisibleStateField = findFieldFast(sicStateClass, "visibleState")
        val stateGetXTransMethod = findMethodFast(sicStateClass, "getXTranslation")
        val stateSetXTransMethod = findMethodFast(sicStateClass, "setXTranslation", Float::class.javaPrimitiveType!!)

        val showHideClass = findClass(
            "com.nothing.systemui.statusbar.phone.NTStatusIconShowHideController",
            suppressError = true
        )
        val shIsLayoutVisibleMethod = findMethodFast(
            showHideClass,
            "isLayoutVisible",
            View::class.java,
            Boolean::class.javaPrimitiveType!!
        )
        val shSettledAdvFracMethod = findMethodFast(showHideClass, "settledAdvanceFraction", View::class.java)
        val shAdvFracMethod = findMethodFast(showHideClass, "advanceFraction", View::class.java)
        val shGetManagedShiftMethod = findMethodFast(
            showHideClass,
            "getManagedXShift",
            View::class.java,
            Int::class.javaPrimitiveType!!
        )
        val shLocationNameMethod = findMethodFast(showHideClass, "locationName")

        val sbivClass = findClass("$SYSTEMUI_PACKAGE.statusbar.StatusBarIconView", suppressError = true)
        val sbivGetVisStateMethod = findMethodFast(sbivClass, "getVisibleState")
        val sbivGetIconScaleMethod = findMethodFast(sbivClass, "getIconScale")

        val netSpeedClass = findClass(
            "com.nothing.systemui.statusbar.policy.networkspeed.NetworkSpeedView",
            suppressError = true
        )
        val nsVisibleStateField = findFieldFast(netSpeedClass, "mVisibleState")
        val nsSpeedDrawableField = findFieldFast(netSpeedClass, "mSpeedDrawable")
        val nsUnitDrawableField = findFieldFast(netSpeedClass, "mUnitDrawable")

        val numDrawClass = findClass(
            "com.nothing.systemui.statusbar.policy.networkspeed.NetworkSpeedNumberTextDrawable",
            suppressError = true
        )
        val numPaintField = findFieldFast(numDrawClass, "textPaint")
        val numTextField = findFieldFast(numDrawClass, "speedText")
        val numInsetField = findFieldFast(numDrawClass, "insetEnabled")
        val numHScaleField = findFieldFast(numDrawClass, "hScale")

        val unitDrawClass = findClass(
            "com.nothing.systemui.statusbar.policy.networkspeed.NetworkSpeedUnitTextDrawable",
            suppressError = true
        )
        val unitPaintField = findFieldFast(unitDrawClass, "textPaint")
        val unitTextField = findFieldFast(unitDrawClass, "unitText")
        val unitInsetField = findFieldFast(unitDrawClass, "insetEnabled")
        val unitHScaleField = findFieldFast(unitDrawClass, "hScale")

        val ntMobileTypeAnimatorClass = findClass(
            "com.nothing.systemui.statusbar.pipeline.mobile.ui.binder.NTMobileTypeAnimator",
            suppressError = true
        )
        val ntAnimInstanceField = findFieldFast(ntMobileTypeAnimatorClass, "INSTANCE")
        val ntAnimGetStateMethod = findMethodFast(ntMobileTypeAnimatorClass, "getState", View::class.java)
        val ntAnimStateClass = findClass(
            "com.nothing.systemui.statusbar.pipeline.mobile.ui.binder.NTMobileTypeAnimator\$State",
            suppressError = true
        )
        val ntAnimStateGetFactorMethod = findMethodFast(ntAnimStateClass, "getFactor")
        var ntMobileTypeAnimatorInstance: Any? = ntAnimInstanceField?.get(null)

        val dotCtrlClass = findClass(
            "com.nothing.systemui.statusbar.events.NTPrivacyDotViewController",
            suppressError = true
        )
        val dotTrField = findFieldFast(dotCtrlClass, "tr")
        val dotSizeField = findFieldFast(dotCtrlClass, "mDotSize")
        val dotWmField = findFieldFast(dotCtrlClass, "mWindowManager")

        fun getSlotFast(view: View, meta: ViewMeta = metaOf(view)): String {
            meta.slot?.let { return it }
            val cls = view.javaClass
            val m = slotMethodCache[cls] ?: (findMethodFast(cls, "getSlot") ?: sentinelMissingMethod).also {
                slotMethodCache[cls] = it
            }
            val slot = if (m !== sentinelMissingMethod) (runCatching { m.invoke(view) as? String }.getOrNull()).orEmpty() else ""
            meta.slot = slot
            return slot
        }

        fun unwrapStatusIconView(view: View): View {
            val cls = view.javaClass
            val m = innerViewMethodCache[cls] ?: (findMethodFast(cls, "getInnerView") ?: sentinelMissingMethod).also {
                innerViewMethodCache[cls] = it
            }
            if (m === sentinelMissingMethod) return view
            return (runCatching { m.invoke(view) as? View }.getOrNull()) ?: view
        }

        fun getIconVisibleStateFast(view: View): Int {
            val cls = view.javaClass
            val m = iconVisStateMethodCache[cls]
                ?: (findMethodFast(cls, "getIconVisibleState") ?: sentinelMissingMethod).also {
                    iconVisStateMethodCache[cls] = it
                }
            if (m === sentinelMissingMethod) return 0
            return (runCatching { m.invoke(view) as? Int }.getOrNull()) ?: 0
        }

        fun unclipSubtree(v: View?) {
            if (v == null) return
            if (v.clipBounds != null) v.clipBounds = null
            if (v is ViewGroup) {
                if (v.clipChildren) v.clipChildren = false
                if (v.clipToPadding) v.clipToPadding = false
                for (k in 0 until v.childCount) {
                    unclipSubtree(v.getChildAt(k))
                }
            }
        }

        fun isTargetStatusIconContainer(container: ViewGroup): Boolean {
            if ("qs" == container.tag) return false
            val meta = metaOf(container)
            if (meta.isSbContainer >= 0) return meta.isSbContainer.toInt() == 1
            val parent = container.parent as? ViewGroup ?: return false
            val isSb = systemIconsId != 0 && parent.id == systemIconsId
            meta.isSbContainer = if (isSb) 1 else 0
            return isSb
        }

        fun defaultSignalHeightPx(res: Resources): Int {
            if (signalSizeDimenId != 0) {
                val h = res.getDimensionPixelSize(signalSizeDimenId)
                if (h > 0) return h
            }
            if (sysIconSizeDimenId != 0) {
                val h = res.getDimensionPixelSize(sysIconSizeDimenId)
                if (h > 0) return h
            }
            return (res.displayMetrics.density * 16f).roundToInt()
        }

        fun getMobileBadgeFactor(mobileType: View): Float {
            if (mobileType.visibility != View.VISIBLE) return 0f
            val animObj = ntMobileTypeAnimatorInstance
                ?: ntAnimInstanceField?.get(null)?.also { ntMobileTypeAnimatorInstance = it }
                ?: return 1f
            val state = ntAnimGetStateMethod?.invoke(animObj, mobileType) ?: return 1f
            return ((ntAnimStateGetFactorMethod?.invoke(state) as? Float) ?: 1f).coerceIn(0f, 1f)
        }

        fun syncMobileTypeBadge(
            mobileRoot: ViewGroup,
            explicitFactor: Float = -1f,
            requestWrapperRelayout: Boolean = false
        ) {
            val mobileGroup = (if (mobileGroupIdCached != 0) {
                mobileRoot.findViewById<ViewGroup>(mobileGroupIdCached)
            } else null) ?: return
            val mobileType = (if (mobileTypeIdCached != 0) {
                mobileGroup.findViewById<ImageView>(mobileTypeIdCached)
            } else null) ?: return
            val mobileSignal = if (mobileSignalIdCached != 0) {
                mobileGroup.findViewById<ImageView>(mobileSignalIdCached)
            } else null

            val rawTypeContainer = if (mobileTypeContainerIdCached != 0) {
                mobileGroup.findViewById<ViewGroup>(mobileTypeContainerIdCached)
            } else null
            val actualContainer = if (rawTypeContainer != null && mobileType.parent === rawTypeContainer) {
                rawTypeContainer
            } else {
                if (rawTypeContainer != null && rawTypeContainer.id != mobileGroupIdCached) {
                    setMarginsInPlace(rawTypeContainer, mobileGroup.layoutDirection, 0, 0)
                }
                null
            }

            setMarginsInPlace(mobileGroup, mobileRoot.layoutDirection, 0, 0)

            val badgeHolder: View = actualContainer ?: mobileType
            var signalHolder: View? = mobileSignal
            while (signalHolder != null && signalHolder.parent !== mobileGroup) {
                signalHolder = signalHolder.parent as? View
            }
            val badgeIdx = mobileGroup.indexOfChild(badgeHolder)
            val sigIdx = if (signalHolder != null) mobileGroup.indexOfChild(signalHolder) else -1
            val isSwappedAfterSignal = badgeIdx >= 0 && sigIdx >= 0 && badgeIdx > sigIdx

            val factor = (if (explicitFactor >= 0f) explicitFactor else getMobileBadgeFactor(mobileType))
                .coerceIn(0f, 1f)
            val drawable = mobileType.drawable
            val isBadgeActive = mobileType.visibility == View.VISIBLE && factor > 0.02f && drawable != null

            if (!isBadgeActive) {
                if (actualContainer != null) {
                    setMarginsInPlace(actualContainer, mobileGroup.layoutDirection, 0, 0)
                }
                val lp = mobileType.layoutParams as? ViewGroup.MarginLayoutParams
                if (lp != null) {
                    if (mobileType.visibility == View.VISIBLE && factor <= 0.02f && lp.width != 0) {
                        lp.width = 0
                    }
                    setMarginsInPlace(mobileType, (mobileType.parent as? View)?.layoutDirection ?: 0, 0, 0)
                }
                return
            }

            val res = mobileRoot.resources
            val fallbackH = defaultSignalHeightPx(res)
            val rawH = (mobileType.layoutParams?.height?.takeIf { it > 0 })
                ?: mobileType.measuredHeight.takeIf { it > 0 }
                ?: fallbackH
            val dw = drawable.intrinsicWidth.takeIf { it > 0 } ?: rawH
            val dh = drawable.intrinsicHeight.takeIf { it > 0 } ?: rawH
            val mtMeta = metaOf(mobileType)
            val drawableIdentity = System.identityHashCode(drawable.constantState ?: drawable)
            val cachedSig = (drawableIdentity.toLong() shl 32) or (rawH.toLong() and 0xFFFFFFFFL)
            val rawW = if (mtMeta.badgeDrawSig == cachedSig && mtMeta.badgeDrawW > 0) {
                mtMeta.badgeDrawW
            } else {
                val oldW = mobileType.layoutParams?.width
                if (oldW != null && oldW != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    mobileType.layoutParams?.width = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                mobileType.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(rawH, View.MeasureSpec.EXACTLY)
                )
                val measured = mobileType.measuredWidth.takeIf { it > 0 }
                    ?: (rawH * dw.toFloat() / dh.toFloat()).roundToInt().coerceAtLeast(1)
                mtMeta.badgeDrawSig = cachedSig
                mtMeta.badgeDrawW = measured
                measured
            }

            val scaledW = (rawW * MOBILE_BADGE_SCALE).roundToInt().coerceAtLeast(1)
            val scaledH = (rawH * MOBILE_BADGE_SCALE).roundToInt().coerceAtLeast(1)
            val badgeSil = scanDrawable(drawable, res, scaledW, scaledH)

            val settledAdvancePx = if (isSwappedAfterSignal) {
                scaledW
            } else {
                val sigDrawable = mobileSignal?.drawable
                val sigH = (mobileSignal?.layoutParams?.height?.takeIf { it > 0 })
                    ?: mobileSignal?.measuredHeight?.takeIf { it > 0 }
                    ?: rawH
                val sigDw = sigDrawable?.intrinsicWidth?.takeIf { it > 0 } ?: sigH
                val sigDh = sigDrawable?.intrinsicHeight?.takeIf { it > 0 } ?: sigH
                val sigW = mobileSignal?.measuredWidth?.takeIf { it > 0 }
                    ?: (sigH * sigDw.toFloat() / sigDh.toFloat()).roundToInt().coerceAtLeast(1)
                val sigSil = scanDrawable(sigDrawable, res, sigW, sigH)

                if (badgeSil != null && sigSil != null) {
                    val rowOffset = ((sigH - rawH) / 2f + badgeShiftUpPx).roundToInt()
                    val originX = solveMobileBadgeOriginX(
                        badgeSil = badgeSil,
                        sigSil = sigSil,
                        rowOffsetInSignal = rowOffset,
                        clearancePx = badgeClearancePx,
                        minLeftProtrusionPx = minBadgeProtrusionPx
                    )
                    (-originX).coerceAtLeast(0)
                } else {
                    (scaledW - context.toPx(5)).coerceAtLeast(0)
                }
            }

            val curAdvancePx = (settledAdvancePx * factor).roundToInt()
            val targetMarginEnd = curAdvancePx - rawW

            if (mobileType.cropToPadding) mobileType.cropToPadding = false
            if (mobileType.scaleType == ImageView.ScaleType.MATRIX) {
                mobileType.scaleType = ImageView.ScaleType.FIT_CENTER
            }
            if (mobileType.pivotX != 0f) mobileType.pivotX = 0f
            if (mobileType.pivotY != 0f) mobileType.pivotY = 0f
            if (mobileType.scaleX != MOBILE_BADGE_SCALE) mobileType.scaleX = MOBILE_BADGE_SCALE
            if (mobileType.scaleY != MOBILE_BADGE_SCALE) mobileType.scaleY = MOBILE_BADGE_SCALE
            if (mobileType.translationX != 0f) mobileType.translationX = 0f
            if (mobileType.translationY != badgeShiftUpPx) mobileType.translationY = badgeShiftUpPx
            if (mobileType.translationZ != 4f) mobileType.translationZ = 4f

            val targetLpWidth = if (factor < 0.999f) rawW else ViewGroup.LayoutParams.WRAP_CONTENT
            var layoutChanged = false

            if (actualContainer != null) {
                if (actualContainer.clipChildren) actualContainer.clipChildren = false
                if (actualContainer.clipToPadding) actualContainer.clipToPadding = false
                if (actualContainer.paddingStart != 0 || actualContainer.paddingEnd != 0 ||
                    actualContainer.paddingTop != 0 || actualContainer.paddingBottom != 0
                ) {
                    actualContainer.setPaddingRelative(0, 0, 0, 0)
                }
                if (actualContainer.translationZ != 4f) actualContainer.translationZ = 4f
                val mLp = mobileType.layoutParams as? ViewGroup.MarginLayoutParams
                if (mLp != null && mLp.width != targetLpWidth) {
                    mLp.width = targetLpWidth
                    layoutChanged = true
                }
                setMarginsInPlace(mobileType, actualContainer.layoutDirection, 0, 0)
                if (setMarginsInPlace(actualContainer, mobileGroup.layoutDirection, 0, targetMarginEnd)) {
                    layoutChanged = true
                }
            } else {
                val mLp = mobileType.layoutParams as? ViewGroup.MarginLayoutParams
                if (mLp != null && mLp.width != targetLpWidth) {
                    mLp.width = targetLpWidth
                    layoutChanged = true
                }
                if (setMarginsInPlace(mobileType, mobileGroup.layoutDirection, 0, targetMarginEnd)) {
                    layoutChanged = true
                }
            }

            metaOf(mobileRoot).badgeRawW = rawW

            if (layoutChanged && requestWrapperRelayout) {
                var p: Any? = mobileRoot
                while (p is ViewGroup) {
                    if (p.clipChildren) p.clipChildren = false
                    if (p.clipToPadding) p.clipToPadding = false
                    if (p.clipBounds != null) p.clipBounds = null
                    if (p.javaClass.simpleName == "NTRiveMobileWrapper") {
                        if (p.layoutParams?.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                            p.layoutParams = p.layoutParams?.apply {
                                width = ViewGroup.LayoutParams.WRAP_CONTENT
                            }
                        }
                        p.requestLayout()
                        return
                    }
                    p = p.parent
                }
                mobileRoot.requestLayout()
            }
        }

        fun applyTabularFontToNetworkSpeed(speedView: View) {
            val speedD = nsSpeedDrawableField?.get(speedView)
            val unitD = nsUnitDrawableField?.get(speedView)
            (speedD?.let { numPaintField?.get(it) as? Paint })?.let { p ->
                if (p.fontFeatureSettings != "tnum, salt") p.fontFeatureSettings = "tnum, salt"
            }
            (unitD?.let { unitPaintField?.get(it) as? Paint })?.let { p ->
                if (p.fontFeatureSettings != "tnum, salt") p.fontFeatureSettings = "tnum, salt"
            }
        }

        fun resolveSpeedLinePacked(
            paint: Paint?,
            text: String?,
            insetEnabled: Boolean,
            hScale: Float,
            rightBound: Int,
            isRtl: Boolean,
            rect: Rect
        ): Long {
            if (paint == null || text.isNullOrEmpty() || rightBound <= 0) return Long.MIN_VALUE
            val insetPx = if (insetEnabled) (hScale * 2f).toInt() else 0
            val avail = (rightBound - insetPx).coerceAtLeast(1)

            val origScaleX = paint.textScaleX
            paint.getTextBounds(text, 0, text.length, rect)
            val squeezed = rect.width() > avail
            if (squeezed) {
                paint.textScaleX = (avail * origScaleX) / rect.width().toFloat()
                paint.getTextBounds(text, 0, text.length, rect)
            }
            val drawX = if (isRtl) insetPx else (avail - rect.width())
            val inkL = drawX + rect.left
            val inkR = drawX + rect.right
            if (squeezed) paint.textScaleX = origScaleX
            return packPair(inkL, inkR)
        }

        fun resolveImageViewInkPacked(img: ImageView, boxW: Int, boxH: Int): Long {
            val d = img.drawable ?: return packPair(0, boxW)
            val contentW = (boxW - img.paddingLeft - img.paddingRight).coerceAtLeast(1)
            val contentH = (boxH - img.paddingTop - img.paddingBottom).coerceAtLeast(1)
            if (sbivClass != null && sbivClass.isInstance(img)) {
                val vs = (sbivGetVisStateMethod?.invoke(img) as? Int) ?: 0
                if (vs == 1) {
                    val dotR = (boxW * 0.2f).roundToInt().coerceAtLeast(2)
                    val cx = boxW / 2
                    return packPair(cx - dotR, cx + dotR)
                }
                val iconScale = ((sbivGetIconScaleMethod?.invoke(img) as? Float) ?: 1f)
                    .takeIf { it > 0f } ?: 1f
                val dw = d.intrinsicWidth.takeIf { it > 0 } ?: contentW
                val dh = d.intrinsicHeight.takeIf { it > 0 } ?: contentH
                val drawW = (dw * iconScale).roundToInt().coerceAtLeast(1)
                val drawH = (dh * iconScale).roundToInt().coerceAtLeast(1)
                val sil = scanDrawable(d, img.resources, drawW, drawH)
                val leftOff = img.paddingLeft + (contentW - drawW) / 2f
                return if (sil != null) {
                    packPair((leftOff + sil.inkLeft).roundToInt(), (leftOff + sil.inkRight).roundToInt())
                } else {
                    packPair(leftOff.roundToInt(), (leftOff + drawW).roundToInt())
                }
            }

            val sil = scanDrawable(d, img.resources, contentW, contentH)
            return if (sil != null) {
                packPair(img.paddingLeft + sil.inkLeft, img.paddingLeft + sil.inkRight)
            } else {
                packPair(img.paddingLeft, boxW - img.paddingRight)
            }
        }

        fun resolveChildOpticalSpanPacked(child: View, useMeasured: Boolean): Long {
            val meta = metaOf(child)
            val rawBoxW = if (useMeasured) {
                child.measuredWidth + child.paddingStart + child.paddingEnd
            } else {
                child.width + child.paddingStart + child.paddingEnd
            }
            if (rawBoxW <= 0) {
                if (meta.lastOptSpan != 0L) return meta.lastOptSpan
                val fallback = defaultSignalHeightPx(child.resources)
                return packSpan(fallback, 0, fallback)
            }

            val rawBoxH = (if (useMeasured) child.measuredHeight else child.height)
                .takeIf { it > 0 } ?: defaultSignalHeightPx(child.resources)
            val inner = unwrapStatusIconView(child)
            val slot = getSlotFast(child, meta)

            var inkL = 0
            var inkR = rawBoxW

            when {
                (netSpeedClass != null && netSpeedClass.isInstance(inner)) || slot == "network_speed" -> {
                    val vs = nsVisibleStateField?.getInt(inner) ?: 0
                    if (vs == 1) {
                        val cx = rawBoxW / 2
                        val r = context.toPx(2).coerceAtLeast(2)
                        inkL = cx - r
                        inkR = cx + r
                    } else {
                        val rightBound = (rawBoxW - inner.paddingEnd).coerceAtLeast(1)
                        val isRtl = inner.layoutDirection == View.LAYOUT_DIRECTION_RTL
                        val speedD = nsSpeedDrawableField?.get(inner)
                        val unitD = nsUnitDrawableField?.get(inner)
                        val numPacked = if (speedD != null) {
                            resolveSpeedLinePacked(
                                numPaintField?.get(speedD) as? Paint,
                                numTextField?.get(speedD) as? String,
                                numInsetField?.getBoolean(speedD) ?: false,
                                numHScaleField?.getFloat(speedD) ?: 1f,
                                rightBound,
                                isRtl,
                                tmpRect
                            )
                        } else Long.MIN_VALUE
                        val unitPacked = if (unitD != null) {
                            resolveSpeedLinePacked(
                                unitPaintField?.get(unitD) as? Paint,
                                unitTextField?.get(unitD) as? String,
                                unitInsetField?.getBoolean(unitD) ?: false,
                                unitHScaleField?.getFloat(unitD) ?: 1f,
                                rightBound,
                                isRtl,
                                tmpRect2
                            )
                        } else Long.MIN_VALUE
                        if (numPacked != Long.MIN_VALUE || unitPacked != Long.MIN_VALUE) {
                            inkL = min(
                                if (numPacked != Long.MIN_VALUE) pairFirst(numPacked) else Int.MAX_VALUE,
                                if (unitPacked != Long.MIN_VALUE) pairFirst(unitPacked) else Int.MAX_VALUE
                            )
                            inkR = max(
                                if (numPacked != Long.MIN_VALUE) pairSecond(numPacked) else Int.MIN_VALUE,
                                if (unitPacked != Long.MIN_VALUE) pairSecond(unitPacked) else Int.MIN_VALUE
                            )
                        }
                    }
                }

                slot == "wifi" || inner.javaClass.simpleName == "ModernStatusBarWifiView" -> {
                    val vs = getIconVisibleStateFast(inner)
                    val wifiGroup = if (wifiGroupIdCached != 0 && inner is ViewGroup) {
                        inner.findViewById<ViewGroup>(wifiGroupIdCached)
                    } else null
                    val wifiSignal = if (wifiSignalIdCached != 0 && inner is ViewGroup) {
                        inner.findViewById<ImageView>(wifiSignalIdCached)
                    } else null
                    if (vs == 0 && wifiGroup != null && wifiSignal != null) {
                        val sigW = (if (useMeasured) wifiSignal.measuredWidth else wifiSignal.width)
                            .takeIf { it > 0 } ?: rawBoxW
                        val sigH = (if (useMeasured) wifiSignal.measuredHeight else wifiSignal.height)
                            .takeIf { it > 0 } ?: rawBoxH
                        val sPacked = resolveImageViewInkPacked(wifiSignal, sigW, sigH)
                        val offset = ((rawBoxW - sigW) / 2f).roundToInt().coerceAtLeast(0)
                        inkL = offset + pairFirst(sPacked)
                        inkR = offset + pairSecond(sPacked)
                    }
                }

                slot == "mobile" || inner.javaClass.simpleName == "ModernStatusBarMobileView" -> {
                    val vs = getIconVisibleStateFast(inner)
                    val mobileGroup = if (mobileGroupIdCached != 0 && inner is ViewGroup) {
                        inner.findViewById<ViewGroup>(mobileGroupIdCached)
                    } else null
                    if (vs == 0 && mobileGroup != null) {
                        val mobileType = if (mobileTypeIdCached != 0) {
                            mobileGroup.findViewById<ImageView>(mobileTypeIdCached)
                        } else null
                        val mobileSignal = if (mobileSignalIdCached != 0) {
                            mobileGroup.findViewById<ImageView>(mobileSignalIdCached)
                        } else null

                        var curX = mobileGroup.paddingStart
                        var minInk = Int.MAX_VALUE
                        var maxInk = Int.MIN_VALUE
                        var sigInkLeftInGroup = Int.MIN_VALUE
                        var badgeInkLeftInGroup = Int.MIN_VALUE
                        var badgeFactor = 0f

                        for (k in 0 until mobileGroup.childCount) {
                            val gc = mobileGroup.getChildAt(k) ?: continue
                            if (gc.visibility == View.GONE) continue
                            val glp = gc.layoutParams as? ViewGroup.MarginLayoutParams
                            val ms = glp?.marginStart ?: 0
                            val me = glp?.marginEnd ?: 0
                            val gw = if (useMeasured) gc.measuredWidth else gc.width
                            val gh = (if (useMeasured) gc.measuredHeight else gc.height)
                                .takeIf { it > 0 } ?: rawBoxH
                            val childStart = curX + ms

                            val containsBadge = mobileType != null && (gc === mobileType ||
                                (gc is ViewGroup && mobileType.parent === gc))
                            val containsSignal = mobileSignal != null && (gc === mobileSignal ||
                                (gc is ViewGroup && mobileSignal.parent === gc))

                            if (containsBadge) {
                                badgeFactor = getMobileBadgeFactor(mobileType)
                                val d = mobileType.drawable
                                if (mobileType.visibility == View.VISIBLE && badgeFactor > 0.02f && d != null) {
                                    val rawW = metaOf(inner).badgeRawW.takeIf { it > 0 }
                                        ?: gw.takeIf { it > 0 } ?: gh
                                    val scW = (rawW * MOBILE_BADGE_SCALE).roundToInt().coerceAtLeast(1)
                                    val scH = (gh * MOBILE_BADGE_SCALE).roundToInt().coerceAtLeast(1)
                                    val bSil = scanDrawable(d, inner.resources, scW, scH)
                                    val bL = childStart + (bSil?.inkLeft ?: 0)
                                    val bR = childStart + (bSil?.inkRight ?: scW)
                                    badgeInkLeftInGroup = bL
                                    if (bR > maxInk) maxInk = bR
                                }
                            } else if (containsSignal) {
                                val sw = (if (useMeasured) mobileSignal.measuredWidth else mobileSignal.width)
                                    .takeIf { it > 0 } ?: gw
                                val sh = (if (useMeasured) mobileSignal.measuredHeight else mobileSignal.height)
                                    .takeIf { it > 0 } ?: gh
                                val sPacked = resolveImageViewInkPacked(mobileSignal, sw, sh)
                                val sAbsL = childStart + pairFirst(sPacked)
                                val sAbsR = childStart + pairSecond(sPacked)
                                sigInkLeftInGroup = sAbsL
                                if (sAbsL < minInk) minInk = sAbsL
                                if (sAbsR > maxInk) maxInk = sAbsR
                            } else if (gw > 0 && gc !is Space) {
                                if (gc is ImageView) {
                                    val iPacked = resolveImageViewInkPacked(gc, gw, gh)
                                    val iL = childStart + pairFirst(iPacked)
                                    val iR = childStart + pairSecond(iPacked)
                                    if (iL < minInk) minInk = iL
                                    if (iR > maxInk) maxInk = iR
                                } else {
                                    if (childStart < minInk) minInk = childStart
                                    if (childStart + gw > maxInk) maxInk = childStart + gw
                                }
                            }

                            curX = childStart + gw + me
                        }

                        if (badgeInkLeftInGroup != Int.MIN_VALUE && sigInkLeftInGroup != Int.MIN_VALUE) {
                            val settledLeft = min(badgeInkLeftInGroup, sigInkLeftInGroup)
                            val interpLeft = (sigInkLeftInGroup +
                                (settledLeft - sigInkLeftInGroup) * badgeFactor).roundToInt()
                            minInk = min(minInk, interpLeft)
                        } else if (badgeInkLeftInGroup != Int.MIN_VALUE) {
                            minInk = min(minInk, badgeInkLeftInGroup)
                        }

                        if (maxInk > minInk && minInk < Int.MAX_VALUE) {
                            inkL = minInk
                            inkR = maxInk
                        }
                    }
                }

                inner is ImageView -> {
                    val iPacked = resolveImageViewInkPacked(inner, rawBoxW, rawBoxH)
                    inkL = pairFirst(iPacked)
                    inkR = pairSecond(iPacked)
                }

                inner is ViewGroup -> {
                    val iconImg = if (bindableIconViewIdCached != 0) {
                        inner.findViewById<ImageView>(bindableIconViewIdCached)
                    } else null
                    if (iconImg != null) {
                        val iw = (if (useMeasured) iconImg.measuredWidth else iconImg.width)
                            .takeIf { it > 0 } ?: rawBoxW
                        val ih = (if (useMeasured) iconImg.measuredHeight else iconImg.height)
                            .takeIf { it > 0 } ?: rawBoxH
                        val iPacked = resolveImageViewInkPacked(iconImg, iw, ih)
                        val off = ((rawBoxW - iw) / 2f).roundToInt().coerceAtLeast(0)
                        inkL = off + pairFirst(iPacked)
                        inkR = off + pairSecond(iPacked)
                    } else {
                        val inset = (density * 0.4f).roundToInt()
                        inkL = inset
                        inkR = (rawBoxW - inset).coerceAtLeast(inkL + 1)
                    }
                }
            }

            if (inkR <= inkL) {
                inkL = 0
                inkR = rawBoxW
            }
            val packed = packSpan(rawBoxW, inkL, inkR)
            meta.lastOptSpan = packed
            return packed
        }

        val batteryOutMetrics = IntArray(4)

        fun resolveBatteryOpticalMetrics(batteryView: View, out: IntArray) {
            out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 0
            if (batteryView is ViewGroup &&
                (batteryView.tag == ICONIFY_SB_BATTERY_ICON_TAG ||
                    batteryView.tag == ICONIFY_LS_BATTERY_ICON_TAG)
            ) {
                var curX = batteryView.paddingStart
                var minInk = Int.MAX_VALUE
                var maxInk = Int.MIN_VALUE
                var userLeftDelta = 0
                var userRightDelta = 0

                for (i in 0 until batteryView.childCount) {
                    val c = batteryView.getChildAt(i) ?: continue
                    if (c.visibility != View.VISIBLE) continue
                    val lp = c.layoutParams as? ViewGroup.MarginLayoutParams
                    val ms = lp?.marginStart ?: 0
                    val me = lp?.marginEnd ?: 0
                    val cw = c.measuredWidth.takeIf { it > 0 }
                        ?: c.width.takeIf { it > 0 }
                        ?: lp?.width?.takeIf { it > 0 }
                        ?: 0
                    val ch = c.measuredHeight.takeIf { it > 0 }
                        ?: c.height.takeIf { it > 0 }
                        ?: lp?.height?.takeIf { it > 0 }
                        ?: defaultSignalHeightPx(c.resources)
                    if (cw <= 0 && c !is TextView) continue

                    val cStart = curX + ms
                    if (c.tag == "iconify_battery_icon") {
                        userLeftDelta = ms - defaultBatterySideMarginPx
                        userRightDelta = me - defaultBatterySideMarginPx
                    }

                    when (c) {
                        is ImageView -> {
                            val sil = scanDrawable(c.drawable, c.resources, cw.coerceAtLeast(1), ch.coerceAtLeast(1))
                            val defInset = (density * 0.4f).roundToInt()
                            val iL = sil?.inkLeft ?: defInset
                            val iR = sil?.inkRight ?: (cw - defInset).coerceAtLeast(iL + 1)
                            if (cStart + iL < minInk) minInk = cStart + iL
                            if (cStart + iR > maxInk) maxInk = cStart + iR
                        }

                        is TextView -> {
                            val text = c.text?.toString().orEmpty()
                            val tw = if (cw > 0) cw else c.paint.measureText(text).roundToInt()
                            if (text.isNotEmpty()) {
                                c.paint.getTextBounds(text, 0, 1, tmpRect)
                                val firstL = tmpRect.left.coerceAtLeast(0)
                                val totalAdv = c.paint.measureText(text)
                                val lastIdx = text.length - 1
                                val prevAdv = if (lastIdx > 0) c.paint.measureText(text, 0, lastIdx) else 0f
                                c.paint.getTextBounds(text, lastIdx, text.length, tmpRect2)
                                val rightTrail = (totalAdv - (prevAdv + tmpRect2.right)).roundToInt().coerceAtLeast(0)
                                val cL = cStart + c.compoundPaddingLeft + firstL
                                val cR = cStart + tw - c.compoundPaddingRight - rightTrail
                                if (cL < minInk) minInk = cL
                                if (cR > maxInk) maxInk = max(cL + 1, cR)
                            }
                            curX = cStart + tw + me
                            continue
                        }

                        else -> {
                            if (cStart < minInk) minInk = cStart
                            if (cStart + cw > maxInk) maxInk = cStart + cw
                        }
                    }
                    curX = cStart + cw + me
                }

                val totalW = (curX + batteryView.paddingEnd).coerceAtLeast(0)
                if (maxInk > minInk && minInk < Int.MAX_VALUE && totalW > 0) {
                    out[0] = minInk
                    out[1] = totalW - maxInk
                    out[2] = userLeftDelta
                    out[3] = userRightDelta
                }
            }
        }

        fun syncSystemIconsSiblings(
            systemIcons: ViewGroup,
            statusIcons: ViewGroup,
            hasVisibleStatusIcons: Boolean
        ): Boolean {
            val sysMeta = metaOf(systemIcons)
            if (!sysMeta.sysRowGuard) {
                sysMeta.sysRowGuard = true
                systemIcons.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    val vis = statusIcons.visibility == View.VISIBLE && statusIcons.width > 0
                    if (syncSystemIconsSiblings(systemIcons, statusIcons, vis)) {
                        systemIcons.post {
                            if (!systemIcons.isLayoutRequested) systemIcons.requestLayout()
                        }
                    }
                }
            }

            var anyChanged = false
            if (systemIcons.paddingStart != 0 || systemIcons.paddingEnd != 0) {
                systemIcons.setPaddingRelative(0, systemIcons.paddingTop, 0, systemIcons.paddingBottom)
                anyChanged = true
            }
            val parentDir = systemIcons.layoutDirection
            if (setMarginsInPlace(statusIcons, parentDir, 0, 0)) anyChanged = true

            var hasPrevVisibleItem = hasVisibleStatusIcons
            var prevRightInkInset = 0
            var prevUserRightDelta = 0

            for (idx in 0 until systemIcons.childCount) {
                val sc = systemIcons.getChildAt(idx) ?: continue
                if (sc === statusIcons) continue

                if (sc.javaClass.simpleName == "ComposeView") {
                    if (sc.visibility != View.GONE) {
                        sc.visibility = View.GONE
                        anyChanged = true
                    }
                    if (setMarginsInPlace(sc, parentDir, 0, 0)) anyChanged = true
                    continue
                }
                if (sc is Space) {
                    if (sc.visibility != View.GONE) {
                        sc.visibility = View.GONE
                        anyChanged = true
                    }
                    if (setMarginsInPlace(sc, parentDir, 0, 0)) anyChanged = true
                    continue
                }
                if (sc.visibility != View.VISIBLE) {
                    if (setMarginsInPlace(sc, parentDir, 0, 0)) anyChanged = true
                    continue
                }

                val isClock = (clockIdCached != 0 && sc.id == clockIdCached) || sc is TextView
                if (isClock && sc is TextView) {
                    if (sc.background == null &&
                        !isDualStatusbarEnabled() &&
                        getClockPosition() == 2 &&
                        (sc.paddingStart != 0 || sc.paddingEnd != rightClockPadEndPx)
                    ) {
                        sc.setPaddingRelative(0, 0, rightClockPadEndPx, 0)
                        anyChanged = true
                    }
                    val text = sc.text?.toString().orEmpty()
                    if (text.isEmpty()) {
                        if (setMarginsInPlace(sc, parentDir, 0, 0)) anyChanged = true
                        continue
                    }

                    val clockLeftInset = if (sc.background != null) {
                        0
                    } else {
                        sc.paint.getTextBounds(text, 0, 1, tmpRect)
                        sc.compoundPaddingLeft + tmpRect.left.coerceAtLeast(0)
                    }
                    val internalSpacePx = if (text.indexOf(' ') >= 0) {
                        sc.paint.measureText(" ").roundToInt()
                    } else {
                        0
                    }
                    val desiredClockGap = if (hasPrevVisibleItem) {
                        val spaceFloor = internalSpacePx + (density * 0.65f).roundToInt().coerceAtLeast(1)
                        max(minClockGapPx, spaceFloor) + prevUserRightDelta
                    } else {
                        0
                    }
                    val targetMarginStart = if (hasPrevVisibleItem) {
                        desiredClockGap - prevRightInkInset - clockLeftInset
                    } else {
                        0
                    }
                    if (setMarginsInPlace(sc, parentDir, targetMarginStart, 0)) anyChanged = true
                    hasPrevVisibleItem = true
                    prevRightInkInset = if (sc.background != null) 0 else sc.compoundPaddingRight
                    prevUserRightDelta = 0
                } else {
                    resolveBatteryOpticalMetrics(sc, batteryOutMetrics)
                    val desiredGap = if (hasPrevVisibleItem) {
                        (iconGapPx + batteryOutMetrics[2]).coerceAtLeast(0)
                    } else {
                        0
                    }
                    val targetMarginStart = if (hasPrevVisibleItem) {
                        desiredGap - prevRightInkInset - batteryOutMetrics[0]
                    } else {
                        0
                    }
                    if (setMarginsInPlace(sc, parentDir, targetMarginStart, 0)) anyChanged = true
                    hasPrevVisibleItem = true
                    prevRightInkInset = batteryOutMetrics[1]
                    prevUserRightDelta = batteryOutMetrics[3]
                }
            }
            return anyChanged
        }
        syncSiblingsBridge = ::syncSystemIconsSiblings

        // Zero-allocation fast hash check: only builds StringBuilder & logs when geometry actually changed!
        fun emitDiagnosticsIfChanged(container: ViewGroup, showHideCtrl: Any?) {
            val cMeta = metaOf(container)
            val parent = container.parent as? ViewGroup
            var hash = container.width * 31 + (parent?.width ?: 0)
            for (i in 0 until container.childCount) {
                val c = container.getChildAt(i) ?: continue
                val st = if (viewStateTagId != 0) c.getTag(viewStateTagId) else null
                val vs = if (st != null && stateVisibleStateField != null) stateVisibleStateField.getInt(st) else 2
                if (vs != 0) continue
                hash = ((hash * 31 + i) * 31 + c.translationX.roundToInt()) * 31 + c.width
            }
            if (parent != null && systemIconsId != 0 && parent.id == systemIconsId) {
                for (j in 0 until parent.childCount) {
                    val sc = parent.getChildAt(j) ?: continue
                    if (sc === container || sc.visibility != View.VISIBLE) continue
                    hash = (hash * 31 + sc.left) * 31 + sc.width
                }
            }
            if (hash == cMeta.diagHash) return

            val now = SystemClock.uptimeMillis()
            if (now - cMeta.diagLastMs < 500L) return
            cMeta.diagHash = hash
            cMeta.diagLastMs = now

            val loc = (showHideCtrl?.let { shLocationNameMethod?.invoke(it) as? String }) ?: "?"
            val sb = StringBuilder(220)
            sb.append('[').append(loc).append("] cW=").append(container.width)

            var prevAbsInkRight = Int.MIN_VALUE
            for (i in 0 until container.childCount) {
                val c = container.getChildAt(i) ?: continue
                val st = if (viewStateTagId != 0) c.getTag(viewStateTagId) else null
                val vs = if (st != null && stateVisibleStateField != null) stateVisibleStateField.getInt(st) else 2
                if (vs != 0) continue
                val packed = resolveChildOpticalSpanPacked(c, useMeasured = false)
                val tx = c.translationX.roundToInt()
                val inkL = spanInkL(packed)
                val inkR = spanInkR(packed)
                val absL = tx + inkL
                val absR = tx + inkR
                if (prevAbsInkRight != Int.MIN_VALUE) {
                    sb.append(" --").append(absL - prevAbsInkRight).append("px--> ")
                } else {
                    sb.append(" | ")
                }
                sb.append(getSlotFast(c).ifEmpty { c.javaClass.simpleName })
                    .append("(box=").append(spanBoxW(packed))
                    .append(" ink=").append(inkL).append("..").append(inkR)
                    .append(" x=").append(tx).append(')')
                prevAbsInkRight = absR
            }

            if (parent != null && systemIconsId != 0 && parent.id == systemIconsId) {
                sb.append(" || sysW=").append(parent.width)
                for (j in 0 until parent.childCount) {
                    val sc = parent.getChildAt(j) ?: continue
                    if (sc === container || sc.visibility != View.VISIBLE) continue
                    val lp = sc.layoutParams as? ViewGroup.MarginLayoutParams
                    sb.append(" + ")
                        .append(sc.tag ?: sc.javaClass.simpleName)
                        .append("(l=").append(sc.left)
                        .append(" w=").append(sc.width)
                        .append(" ms=").append(lp?.marginStart ?: 0)
                        .append(')')
                }
            }
            Log.i(DIAG_TAG, sb.toString())
        }

        netSpeedClass?.hookMethod("onFinishInflate", "updateFontType")
            ?.suppressError()
            ?.runAfter { chain, _ ->
                val view = chain.thisObject as? View ?: return@runAfter
                applyTabularFontToNetworkSpeed(view)
            }

        sicClass?.apply {
            hookMethod("reloadDimens")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val container = chain.thisObject as? ViewGroup ?: return@runCatching
                        if (!isTargetStatusIconContainer(container)) return@runCatching
                        refreshDensityMetricsIfNeeded(container.resources)
                        sicIconSpacingField?.setInt(container, iconGapPx)
                        sicMobileSpacingField?.setInt(container, iconGapPx)
                        sicCastSpacingField?.setInt(container, iconGapPx)
                        if (container.paddingStart != 0 || container.paddingEnd != 0) {
                            container.setPaddingRelative(0, container.paddingTop, 0, container.paddingBottom)
                        }
                    }
                }

            hookMethod("onFinishInflate")
                .suppressError()
                .runAfter { chain, _ ->
                    val container = chain.thisObject as? ViewGroup ?: return@runAfter
                    if (!isTargetStatusIconContainer(container)) return@runAfter
                    (container.layoutParams as? LinearLayout.LayoutParams)?.apply {
                        if (width == 0 && weight > 0f) {
                            width = LinearLayout.LayoutParams.WRAP_CONTENT
                            weight = 0f
                            container.layoutParams = this
                        }
                    }
                }

            hookMethod("resetPaddingToInitialValues")
                .suppressError()
                .runAfter { chain, _ ->
                    val container = chain.thisObject as? ViewGroup ?: return@runAfter
                    if (!isTargetStatusIconContainer(container)) return@runAfter
                    if (container.paddingStart != 0 || container.paddingEnd != 0) {
                        container.setPaddingRelative(0, container.paddingTop, 0, container.paddingBottom)
                    }
                }

            hookMethod("ntClipToRow")
                .suppressError()
                .runAfter { chain, _ ->
                    val container = chain.thisObject as? ViewGroup ?: return@runAfter
                    if (!isTargetStatusIconContainer(container)) return@runAfter
                    if (container.clipBounds != null) container.clipBounds = null
                    if (container.clipChildren) container.clipChildren = false
                    if (container.clipToPadding) container.clipToPadding = false
                }

            hookMethod("onMeasure")
                .suppressError()
                .runBefore { chain ->
                    runCatching {
                        val container = chain.thisObject as? ViewGroup ?: return@runCatching
                        if (!isTargetStatusIconContainer(container)) return@runCatching
                        (container.layoutParams as? LinearLayout.LayoutParams)?.apply {
                            if (width == 0 && weight > 0f) {
                                width = LinearLayout.LayoutParams.WRAP_CONTENT
                                weight = 0f
                            }
                        }
                        if (container.paddingStart != 0 || container.paddingEnd != 0) {
                            container.setPaddingRelative(0, container.paddingTop, 0, container.paddingBottom)
                        }
                        for (i in 0 until container.childCount) {
                            val child = container.getChildAt(i) ?: continue
                            if (child.visibility == View.GONE) continue
                            val slot = getSlotFast(child)
                            if (slot == "mobile") {
                                val lp = child.layoutParams
                                if (lp != null && lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                                }
                                (unwrapStatusIconView(child) as? ViewGroup)?.let { syncMobileTypeBadge(it) }
                            } else if (slot == "network_speed") {
                                applyTabularFontToNetworkSpeed(unwrapStatusIconView(child))
                            }
                        }
                    }
                }

            hookMethod("onMeasure")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val container = chain.thisObject as? ViewGroup ?: return@runCatching
                        if (!isTargetStatusIconContainer(container)) return@runCatching

                        val widthSpec = (chain.args.getOrNull(0) as? Int) ?: return@runCatching
                        val specMode = View.MeasureSpec.getMode(widthSpec)
                        val specSize = View.MeasureSpec.getSize(widthSpec)

                        @Suppress("UNCHECKED_CAST")
                        val measureViews = sicMeasureViewsField?.get(container) as? ArrayList<View>
                            ?: return@runCatching
                        val showHideCtrl = sicGetShowHideCtrlMethod?.invoke(container)
                        val shouldRestrict = sicShouldRestrictField?.getBoolean(container) ?: true
                        val maxIcons = sicMaxIconsField?.getInt(container) ?: 20
                        val underflowW = sicUnderflowWField?.getInt(container) ?: 0

                        val count = measureViews.size
                        val iconLimit = if (count > maxIcons) maxIcons - 1 else maxIcons
                        val overflowByCount = shouldRestrict && count > maxIcons

                        var totalOpticalW = container.paddingLeft + container.paddingRight
                        var placed = 0
                        var prevFrac = 1f
                        var underflowAdded = false

                        for (step in 0 until count) {
                            val view = measureViews[count - 1 - step]
                            val packed = resolveChildOpticalSpanPacked(view, useMeasured = true)
                            val frac = ((showHideCtrl?.let { shSettledAdvFracMethod?.invoke(it, view) as? Float })
                                ?: 1f).coerceIn(0f, 1f)

                            if (!shouldRestrict || (placed < iconLimit && !underflowAdded)) {
                                if (placed > 0) {
                                    totalOpticalW += (iconGapPx * min(frac, prevFrac)).roundToInt()
                                }
                                totalOpticalW += (spanOptW(packed) * frac).roundToInt()
                                prevFrac = frac
                                placed++
                            } else if (!underflowAdded) {
                                totalOpticalW += underflowW
                                underflowAdded = true
                            }
                        }

                        val needsUnderflow: Boolean
                        val decidedFromExactly: Boolean
                        val finalMeasuredW: Int

                        when (specMode) {
                            View.MeasureSpec.EXACTLY -> {
                                needsUnderflow = overflowByCount || totalOpticalW > specSize
                                decidedFromExactly = true
                                finalMeasuredW = specSize
                            }

                            View.MeasureSpec.AT_MOST -> {
                                needsUnderflow = overflowByCount || totalOpticalW > specSize
                                decidedFromExactly = false
                                finalMeasuredW = min(totalOpticalW, specSize)
                            }

                            else -> {
                                needsUnderflow = overflowByCount
                                decidedFromExactly = false
                                finalMeasuredW = totalOpticalW
                            }
                        }

                        setMeasuredDimensionMethod?.invoke(
                            container,
                            finalMeasuredW.coerceAtLeast(0),
                            container.measuredHeight
                        )
                        sicNeedsUnderflowField?.setBoolean(container, needsUnderflow)
                        sicDecidedExactlyField?.setBoolean(container, decidedFromExactly)
                        sicNtNeedWField?.setInt(
                            container,
                            if (needsUnderflow) totalOpticalW else min(totalOpticalW, finalMeasuredW)
                        )

                        val parent = container.parent as? ViewGroup
                        if (parent != null && systemIconsId != 0 && parent.id == systemIconsId) {
                            syncSystemIconsSiblings(
                                systemIcons = parent,
                                statusIcons = container,
                                hasVisibleStatusIcons = count > 0 && finalMeasuredW > 0
                            )
                        }
                    }
                }

            hookMethod("calculateIconTranslations")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val container = chain.thisObject as? ViewGroup ?: return@runCatching
                        if (!isTargetStatusIconContainer(container) || viewStateTagId == 0) return@runCatching
                        val ntRawVisibleMethod = sicNtRawVisibleMethod ?: return@runCatching

                        @Suppress("UNCHECKED_CAST")
                        val layoutStates = sicLayoutStatesField?.get(container) as? ArrayList<Any>
                            ?: return@runCatching
                        val showHideCtrl = sicGetShowHideCtrlMethod?.invoke(container)
                        val shouldRestrict = sicShouldRestrictField?.getBoolean(container) ?: true
                        val maxIcons = sicMaxIconsField?.getInt(container) ?: 20
                        val maxDots = sicMaxDotsField?.getInt(container) ?: 0
                        val staticDotDiameter = sicStaticDotDiamField?.getInt(container) ?: 0
                        val dotPadding = sicDotPaddingField?.getInt(container) ?: 0
                        val iconDotFrameWidth = sicIconDotFrameWField?.getInt(container) ?: 0
                        val underflowW = sicUnderflowWField?.getInt(container) ?: 0
                        val needsUnderflow = sicNeedsUnderflowField?.getBoolean(container) ?: false

                        layoutStates.clear()
                        val width = container.width.toFloat()
                        val padStart = container.paddingStart.toFloat()
                        val padEnd = container.paddingEnd.toFloat()

                        var cursor = width - padEnd
                        var placed = 0
                        var prevFrac = 1f

                        for (i in container.childCount - 1 downTo 0) {
                            val child = container.getChildAt(i) ?: continue
                            val viewState = child.getTag(viewStateTagId) ?: continue
                            val cMeta = metaOf(child)

                            if (!cMeta.unclipped) {
                                unclipSubtree(child)
                                cMeta.unclipped = true
                            }

                            val rawVis = (ntRawVisibleMethod.invoke(container, child) as? Boolean) ?: false
                            val layoutVis = (showHideCtrl?.let {
                                shIsLayoutVisibleMethod?.invoke(it, child, rawVis) as? Boolean
                            }) ?: rawVis

                            if (!layoutVis) {
                                stateVisibleStateField?.setInt(viewState, 2)
                                stateSetXTransMethod?.invoke(viewState, width)
                                continue
                            }

                            val packed = resolveChildOpticalSpanPacked(child, useMeasured = false)
                            val optW = spanOptW(packed).toFloat()
                            val frac = ((showHideCtrl?.let { shAdvFracMethod?.invoke(it, child) as? Float })
                                ?: 1f).coerceIn(0f, 1f)
                            val managedShift = (showHideCtrl?.let {
                                shGetManagedShiftMethod?.invoke(it, child, iconDotFrameWidth) as? Float
                            }) ?: 0f

                            val rightInkTarget = if (placed > 0) {
                                cursor - iconGapPx * min(frac, prevFrac)
                            } else {
                                cursor
                            }
                            val nextCursor = rightInkTarget - optW * frac
                            val childX = nextCursor - spanInkL(packed)

                            stateVisibleStateField?.setInt(viewState, 0)
                            stateSetXTransMethod?.invoke(viewState, childX + managedShift)
                            layoutStates.add(0, viewState)

                            cursor = nextCursor
                            prevFrac = frac
                            placed++
                        }

                        val totalVisible = layoutStates.size
                        val maxVisible = if (totalVisible > maxIcons) maxIcons - 1 else maxIcons
                        var underflowStart = max(padStart, width - padEnd - underflowW).toInt()
                        var firstUnderflowIdx = -1
                        var kept = 0

                        for (idx in totalVisible - 1 downTo 0) {
                            val st = layoutStates[idx]
                            val xTrans = (stateGetXTransMethod?.invoke(st) as? Float) ?: 0f
                            if ((needsUnderflow && xTrans < padStart + underflowW) ||
                                (shouldRestrict && kept >= maxVisible)
                            ) {
                                firstUnderflowIdx = idx
                                break
                            }
                            underflowStart = max(padStart, xTrans - underflowW - iconGapPx).toInt()
                            kept++
                        }
                        sicUnderflowStartField?.setInt(container, underflowStart)

                        if (firstUnderflowIdx != -1) {
                            val dotStep = staticDotDiameter + dotPadding
                            var dotX = (underflowStart + underflowW - iconDotFrameWidth).toFloat()
                            var dots = 0
                            for (idx in firstUnderflowIdx downTo 0) {
                                val st = layoutStates[idx]
                                if (dots < maxDots) {
                                    stateSetXTransMethod?.invoke(st, dotX)
                                    stateVisibleStateField?.setInt(st, 1)
                                    dotX -= dotStep
                                    dots++
                                } else {
                                    stateVisibleStateField?.setInt(st, 2)
                                }
                            }
                        }

                        if (container.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                            for (i in 0 until container.childCount) {
                                val child = container.getChildAt(i) ?: continue
                                val st = child.getTag(viewStateTagId) ?: continue
                                val xTrans = (stateGetXTransMethod?.invoke(st) as? Float) ?: 0f
                                stateSetXTransMethod?.invoke(st, width - xTrans - child.width)
                            }
                        }
                    }
                }

            hookMethod("applyIconStates")
                .suppressError()
                .runAfter { chain, _ ->
                    if (!Log.isLoggable(DIAG_TAG, Log.DEBUG)) return@runAfter
                    runCatching {
                        val container = chain.thisObject as? ViewGroup ?: return@runCatching
                        if (!isTargetStatusIconContainer(container)) return@runCatching
                        val showHideCtrl = sicGetShowHideCtrlMethod?.invoke(container)
                        emitDiagnosticsIfChanged(container, showHideCtrl)
                    }
                }
        }

        showHideClass?.hookMethod("applyClip")
            ?.suppressError()
            ?.intercept { chain ->
                val v = chain.args.firstOrNull() as? View
                if (v != null && v.clipBounds != null) v.clipBounds = null
                null
            }

        findClass("com.nothing.systemui.statusbar.policy.bluetooth.NTRiveStatusBarIconWrapper", suppressError = true)
            ?.hookMethod("setInner")
            ?.suppressError()
            ?.runAfter { chain, _ ->
                runCatching {
                    val wrapper = chain.thisObject as? ViewGroup ?: return@runCatching
                    unclipSubtree(wrapper)
                    val meta = metaOf(wrapper)
                    meta.unclipped = true
                    if (getSlotFast(wrapper, meta) == "mobile") {
                        val lp = wrapper.layoutParams
                        if (lp != null && lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                            wrapper.layoutParams = lp
                        }
                    }
                }
            }

        hookLayout()
            .packageName(SYSTEMUI_PACKAGE)
            .resource("layout", "status_bar")
            .suppressError()
            .run { liparam ->
                val systemIcons = liparam.view.findViewById<ViewGroup>(
                    if (systemIconsId != 0) systemIconsId
                    else liparam.res.getIdentifier("system_icons", "id", SYSTEMUI_PACKAGE)
                ) ?: return@run
                systemIcons.setPaddingRelative(0, systemIcons.paddingTop, 0, systemIcons.paddingBottom)
                val statusIcons = systemIcons.findViewById<ViewGroup>(
                    if (statusIconsId != 0) statusIconsId
                    else liparam.res.getIdentifier("statusIcons", "id", SYSTEMUI_PACKAGE)
                )
                statusIcons?.setPaddingRelative(0, statusIcons.paddingTop, 0, statusIcons.paddingBottom)
                (statusIcons?.layoutParams as? LinearLayout.LayoutParams)?.apply {
                    width = LinearLayout.LayoutParams.WRAP_CONTENT
                    weight = 0f
                    statusIcons.layoutParams = this
                }
            }

        findClass("$SYSTEMUI_PACKAGE.statusbar.pipeline.mobile.ui.binder.MobileIconBinder", suppressError = true)
            ?.hookMethod("bind")
            ?.suppressError()
            ?.runAfter { chain, _ ->
                runCatching {
                    val mobileView = chain.args.firstOrNull() as? ViewGroup ?: return@runCatching
                    unclipSubtree(mobileView)
                    syncMobileTypeBadge(mobileView)
                }
            }

        findClass("$SYSTEMUI_PACKAGE.statusbar.pipeline.mobile.ui.binder.MobileIconBinderKairos", suppressError = true)
            ?.hookMethod("bind")
            ?.suppressError()
            ?.runAfter { chain, _ ->
                runCatching {
                    val mobileView = chain.args.firstOrNull { it is ViewGroup } as? ViewGroup ?: return@runCatching
                    unclipSubtree(mobileView)
                    syncMobileTypeBadge(mobileView)
                }
            }

        fun findMobileRoot(view: View): ViewGroup? {
            var p = view.parent
            while (p is ViewGroup) {
                if (p.javaClass.simpleName == "ModernStatusBarMobileView") return p
                p = p.parent
            }
            return null
        }

        ntMobileTypeAnimatorClass?.apply {
            hookMethod("setVisible")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val mobileType = chain.args.firstOrNull() as? View ?: return@runCatching
                        findMobileRoot(mobileType)?.let { syncMobileTypeBadge(it, requestWrapperRelayout = true) }
                    }
                }

            hookMethod("applyFixedMatrix")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val mobileType = chain.args.firstOrNull() as? View ?: return@runCatching
                        ntMobileTypeAnimatorInstance = chain.thisObject
                        findMobileRoot(mobileType)?.let { syncMobileTypeBadge(it, requestWrapperRelayout = false) }
                    }
                }

            hookMethod("applyWidth")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val mobileType = chain.args.firstOrNull() as? View ?: return@runCatching
                        val factor = (chain.args.getOrNull(3) as? Float) ?: 1f
                        ntMobileTypeAnimatorInstance = chain.thisObject
                        findMobileRoot(mobileType)?.let {
                            syncMobileTypeBadge(it, explicitFactor = factor, requestWrapperRelayout = true)
                        }
                    }
                }

            hookMethod("restoreLayout")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val mobileType = chain.args.firstOrNull() as? View ?: return@runCatching
                        ntMobileTypeAnimatorInstance = chain.thisObject
                        findMobileRoot(mobileType)?.let { syncMobileTypeBadge(it, requestWrapperRelayout = true) }
                    }
                }
        }

        findClass("$SYSTEMUI_PACKAGE.statusbar.pipeline.wifi.ui.binder.WifiViewBinder", suppressError = true)
            ?.hookMethod("bind")
            ?.suppressError()
            ?.runAfter { chain, _ ->
                runCatching {
                    val wifiView = chain.args.firstOrNull() as? ViewGroup ?: return@runCatching
                    if (wifiView.paddingStart != 0 || wifiView.paddingEnd != 0) {
                        wifiView.setPaddingRelative(0, wifiView.paddingTop, 0, wifiView.paddingBottom)
                    }
                }
            }

        findClass("com.nothing.systemui.statusbar.phone.CentralSurfacesImplEx", suppressError = true)
            ?.apply {
                hookMethod("playShiftSystemIconsAnimation").suppressError().intercept { _ -> null }
                hookMethod("lambda\$playShiftSystemIconsAnimation\$6").suppressError().intercept { _ -> null }
            }

        findClass("com.nothing.systemui.statusbar.phone.KeyguardStatusBarViewControllerEx", suppressError = true)
            ?.hookMethod("updatePersistentDot")
            ?.suppressError()
            ?.intercept { _ -> null }

        var lastDotCalcMs = 0L
        var lastDotCalcKey = ""
        var lastDotCalcResult: Pair<Int, Int>? = null

        fun computeColonDotPosition(ctrl: Any?): Pair<Int, Int>? {
            if (isDualStatusbarEnabled() || getClockPosition() != 2) return null
            val clock = (if (clockIdCached != 0) getPhoneStatusBarView()?.findViewById<TextView>(clockIdCached) else null)
                ?: getClockView()
                ?: return null
            if (!clock.isAttachedToWindow || clock.width <= 0 || clock.height <= 0 || clock.visibility != View.VISIBLE) {
                return null
            }
            val text = clock.text?.toString().orEmpty()
            val tr = ctrl?.let { dotTrField?.get(it) as? View }
            val now = SystemClock.uptimeMillis()
            val parentLeft = (clock.parent as? View)?.left ?: 0
            val key = "$text|${clock.left}|$parentLeft|${clock.compoundPaddingLeft}|${clock.top}|${tr?.width ?: 0}x${tr?.height ?: 0}"
            if (now - lastDotCalcMs < 64L && key == lastDotCalcKey && lastDotCalcResult != null) {
                return lastDotCalcResult
            }

            clock.getLocationOnScreen(tmpLoc)
            val displayW = clock.resources.displayMetrics.widthPixels
            val mDotSize = (ctrl?.let { dotSizeField?.getInt(it) })?.takeIf { it > 0 } ?: dotFallbackTopPx
            if (tr != null && (tr.measuredWidth == 0 || tr.measuredHeight == 0)) {
                tr.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
            }
            val trW = tr?.width?.takeIf { it > 0 } ?: tr?.measuredWidth?.takeIf { it > 0 } ?: mDotSize
            val trH = tr?.height?.takeIf { it > 0 } ?: tr?.measuredHeight?.takeIf { it > 0 } ?: mDotSize

            val dotView = if (privacyDotIdCached != 0) tr?.findViewById<View>(privacyDotIdCached) else null
            val dotCenterFromTrRight = if (dotView != null && dotView.width > 0 && tr != null && tr.width > 0) {
                trW - (dotView.left + dotView.width / 2f)
            } else {
                trW / 2f
            }
            val dotCenterFromTrTop = if (dotView != null && dotView.height > 0 && tr != null && tr.height > 0) {
                dotView.top + dotView.height / 2f
            } else {
                trH / 2f
            }

            val paint = clock.paint
            val colonIdx = text.indexOf(':')
            val anchorInText = if (colonIdx >= 0) {
                clock.layout?.let { layout ->
                    (layout.getPrimaryHorizontal(colonIdx) + layout.getPrimaryHorizontal(colonIdx + 1)) / 2f
                } ?: (paint.measureText(text, 0, colonIdx) + paint.measureText(text, colonIdx, colonIdx + 1) / 2f)
            } else {
                (clock.width - clock.compoundPaddingLeft - clock.compoundPaddingRight) / 2f
            }
            val anchorCenterX = tmpLoc[0] + clock.compoundPaddingLeft + anchorInText
            val lpX = Math.round(displayW - anchorCenterX - dotCenterFromTrRight).coerceAtLeast(0)

            paint.getTextBounds("8", 0, 1, tmpRect)
            val digitsTopY = (tmpLoc[1] + clock.baseline + tmpRect.top).toFloat()
            val lpY = Math.round(digitsTopY / 2f + dotExtraDownPx - dotCenterFromTrTop).coerceAtLeast(0)

            val result = lpX to lpY
            lastDotCalcMs = now
            lastDotCalcKey = key
            lastDotCalcResult = result
            return result
        }

        dotCtrlClass?.apply {
            hookMethod("getPrivacyPaddingTop")
                .suppressError()
                .intercept { chain ->
                    val rotation = (chain.args.getOrNull(0) as? Int) ?: 0
                    if (rotation == 0 && !isDualStatusbarEnabled() && getClockPosition() == 2) {
                        computeColonDotPosition(chain.thisObject)?.second ?: dotFallbackTopPx
                    } else {
                        chain.proceed()
                    }
                }

            hookMethod("getPrivacyPaddingStart")
                .suppressError()
                .intercept { chain ->
                    val rotation = (chain.args.getOrNull(0) as? Int) ?: 0
                    val isRtl = (chain.args.getOrNull(1) as? Boolean) ?: false
                    if (rotation == 0 && !isRtl && !isDualStatusbarEnabled() && getClockPosition() == 2) {
                        computeColonDotPosition(chain.thisObject)?.first
                            ?: (((chain.proceed() as? Int) ?: 0) + dotFallbackExtraStartPx)
                    } else {
                        chain.proceed()
                    }
                }

            hookMethod("updatePosition")
                .suppressError()
                .runAfter { chain, _ ->
                    runCatching {
                        val ctrl = chain.thisObject ?: return@runCatching
                        val tr = dotTrField?.get(ctrl) as? View ?: return@runCatching
                        val trMeta = metaOf(tr)
                        if (!trMeta.dotListenerInstalled) {
                            trMeta.dotListenerInstalled = true
                            tr.addOnLayoutChangeListener { v, l, t, r, b, oldL, oldT, oldR, oldB ->
                                if ((r - l) != (oldR - oldL) || (b - t) != (oldB - oldT)) {
                                    if ((r - l) > 0 && (b - t) > 0) {
                                        val pos = computeColonDotPosition(ctrl) ?: return@addOnLayoutChangeListener
                                        val wlp = v.layoutParams as? WindowManager.LayoutParams
                                            ?: return@addOnLayoutChangeListener
                                        if (wlp.x != pos.first || wlp.y != pos.second) {
                                            wlp.x = pos.first
                                            wlp.y = pos.second
                                            val wm = dotWmField?.get(ctrl) as? WindowManager
                                            v.post { runCatching { wm?.updateViewLayout(v, wlp) } }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
        }

        listOf("privacy_dot", "privacy_dot_top_right").forEach { layoutName ->
            hookLayout()
                .packageName(SYSTEMUI_PACKAGE)
                .resource("layout", layoutName)
                .suppressError()
                .run { liparam ->
                    runCatching {
                        val root = liparam.view as? ViewGroup ?: return@runCatching
                        root.setPaddingRelative(root.paddingStart, 0, root.paddingEnd, 0)
                        val dotId = liparam.res.getIdentifier("privacy_dot", "id", SYSTEMUI_PACKAGE)
                        val dotView = if (dotId != 0) root.findViewById<View>(dotId) else root.getChildAt(0)
                        dotView?.apply {
                            (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                                topMargin = 0
                                layoutParams = this
                            }
                        }
                    }
                }
        }
    }
}
