package com.drdisagree.iconify.xposed.modules.statusbar

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.TypedValue
import com.drdisagree.iconify.data.common.Const.SYSTEMUI_PACKAGE
import com.drdisagree.iconify.data.keys.XposedKey
import com.drdisagree.iconify.xposed.ModPack
import com.drdisagree.iconify.xposed.core.PackageParam
import com.drdisagree.iconify.xposed.core.compose.ComposeToolkit
import com.drdisagree.iconify.xposed.core.hook.hookMethod
import com.drdisagree.iconify.xposed.core.hook.hookMethodMatchPattern
import com.drdisagree.iconify.xposed.core.hook.proceedWithArgs
import com.drdisagree.iconify.xposed.core.hook.runAfter
import com.drdisagree.iconify.xposed.core.log.log
import com.drdisagree.iconify.xposed.core.reflect.callMethodSilently
import com.drdisagree.iconify.xposed.core.reflect.findClass
import com.drdisagree.iconify.xposed.core.reflect.getFieldSilently
import com.drdisagree.iconify.xposed.core.reflect.setFieldSilently
import com.drdisagree.iconify.xposed.modules.extras.callbacks.ConfigurationCallback
import com.drdisagree.iconify.xposed.utils.XPrefs.Xprefs
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("DiscouragedApi")
class ComposeSignalIcon(context: Context) : ModPack(context) {

    private class PendingSignal(
        val lambdaPrefix: String,
        val drawables: List<Drawable>,
        val color: Int,
        val sizeDp: Pair<Float, Float>?
    )

    @Volatile
    private var useDrawableSignalIcon = false
    private var sizeMethod: Method? = null
    private var modifierCompanion: Any? = null
    @Volatile
    private var hookFailed = false
    private var toArgbMethod: Method? = null
    private val constantStateCache = ConcurrentHashMap<Int, Drawable.ConstantState>()
    private val xmlResIdCache = ConcurrentHashMap<Int, Int>()
    private val xmlDrawableCache = ConcurrentHashMap<Int, Drawable>()
    private val stackedResIdCache = ConcurrentHashMap<Int, Int>()
    private val pendingSignal = ThreadLocal<PendingSignal?>()

    private fun clearDrawableCaches() {
        constantStateCache.clear()
        xmlResIdCache.clear()
        xmlDrawableCache.clear()
        stackedResIdCache.clear()
    }

    override fun updatePrefs(vararg key: String) {
        Xprefs.apply {
            useDrawableSignalIcon = getBoolean(XposedKey.STATUSBAR_DRAWABLE_SIGNAL_ICON)
        }
        clearDrawableCaches()
    }

    override fun handleLoadPackage(packageParam: PackageParam) {
        runCatching {
            ConfigurationCallback.getInstance().registerConfigListener(
                object : ConfigurationCallback.ConfigurationListener {
                    override fun onThemeChanged() = clearDrawableCaches()
                    override fun onDensityOrFontScaleChanged() = clearDrawableCaches()
                    override fun onUiModeChanged() = clearDrawableCaches()
                }
            )
        }

        val mobileIconClass = findClass(MOBILE_ICON_CLASS, suppressError = true)
        val stackedMobileIconClass = findClass(STACKED_MOBILE_ICON_CLASS, suppressError = true)
        if (mobileIconClass == null && stackedMobileIconClass == null) return

        toArgbMethod = ComposeToolkit.loadClass(COLOR_KT_CLASS)?.methods?.firstOrNull { method ->
            (method.name == "toArgb" || method.name.startsWith("toArgb-")) &&
                    method.parameterTypes.contentEquals(arrayOf(Long::class.javaPrimitiveType))
        }
        sizeMethod = listOf("requiredSize", "size").firstNotNullOfOrNull { name ->
            ComposeToolkit.modifierFunction(
                SIZE_KT_CLASS,
                name,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
        }
        modifierCompanion = try {
            ComposeToolkit.loadClass(ComposeToolkit.MODIFIER_CLASS)?.getField("Companion")?.get(null)
        } catch (_: Throwable) {
            null
        }

        mobileIconClass
            .hookMethodMatchPattern("MobileSignalIcon(-.*)?")
            .suppressError()
            .intercept(signalHook(MOBILE_ICON_CLASS, ::singleSizeSp) { args, parameterTypes ->
                val modelIndex =
                    parameterTypes.indexOfFirst { it.name.endsWith(CELLULAR_MODEL_SUFFIX) }
                if (modelIndex == -1) null else listOf(args[modelIndex])
            })

        stackedMobileIconClass
            .hookMethodMatchPattern("StackedMobileIcon(-.*)?")
            .suppressError()
            .intercept(signalHook(STACKED_MOBILE_ICON_CLASS, ::stackedSizeSp) { args, parameterTypes ->
                val dualSimIndex = parameterTypes.indexOfFirst { it.name.endsWith(DUAL_SIM_SUFFIX) }
                if (dualSimIndex == -1) {
                    null
                } else {
                    val dualSim = args[dualSimIndex] ?: return@signalHook null
                    listOf(
                        dualSim.getFieldSilently("primary")
                            ?: dualSim.callMethodSilently("getPrimary"),
                        dualSim.getFieldSilently("secondary")
                            ?: dualSim.callMethodSilently("getSecondary")
                    )
                }
            })

        findClass(CANVAS_KT_CLASS, suppressError = true)
            .hookMethodMatchPattern("Canvas(-.*)?")
            .suppressError()
            .intercept { chain ->
                chain.proceedWithArgs { args ->
                    val pending = pendingSignal.get() ?: return@proceedWithArgs

                    val parameterTypes = (chain.executable as Method).parameterTypes
                    val onDrawIndex = parameterTypes.indexOfFirst { it.name == FUNCTION1_CLASS }
                    if (onDrawIndex == -1) return@proceedWithArgs

                    val original = args[onDrawIndex] ?: return@proceedWithArgs
                    if (!original.javaClass.name.startsWith(pending.lambdaPrefix)) return@proceedWithArgs

                    val drawer = ComposeToolkit.function1("IconifySignalIcon") { drawScope ->
                        try {
                            drawSignal(drawScope!!, pending.drawables, pending.color)
                        } catch (throwable: Throwable) {
                            hookFailed = true
                            log(this@ComposeSignalIcon, throwable)
                            ComposeToolkit.invokeFunction(original, drawScope)
                        }
                    } ?: return@proceedWithArgs

                    args[onDrawIndex] = drawer

                    val sizeDp = pending.sizeDp ?: return@proceedWithArgs
                    val modifierIndex =
                        parameterTypes.indexOfFirst { it.name == ComposeToolkit.MODIFIER_CLASS }
                    if (modifierIndex == -1) return@proceedWithArgs
                    val modifier = args[modifierIndex] ?: return@proceedWithArgs
                    val companion = modifierCompanion ?: return@proceedWithArgs

                    try {
                        val sizeModifier = sizeMethod?.invoke(
                            null,
                            companion,
                            sizeDp.first,
                            sizeDp.second
                        ) ?: return@proceedWithArgs
                        ComposeToolkit.then(sizeModifier, modifier)?.let {
                            args[modifierIndex] = it
                        }
                    } catch (throwable: Throwable) {
                        log(this@ComposeSignalIcon, throwable)
                    }
                }
            }

        hookXmlSignalDrawable()
    }

    private fun hookXmlSignalDrawable() {
        val paintFieldCache = HashMap<Class<*>, java.lang.reflect.Field?>(4)

        fun getPaintColorFast(drawable: Drawable): Int {
            val cls = drawable.javaClass
            val field = if (paintFieldCache.containsKey(cls)) {
                paintFieldCache[cls]
            } else {
                var f: java.lang.reflect.Field? = null
                var cur: Class<*>? = cls
                while (cur != null && f == null) {
                    f = runCatching { cur.getDeclaredField("mForegroundPaint") }.getOrNull()
                        ?: runCatching { cur.getDeclaredField("mPaint") }.getOrNull()
                    cur = cur.superclass
                }
                f?.isAccessible = true
                paintFieldCache[cls] = f
                f
            }
            val paint = field?.let { runCatching { it.get(drawable) as? android.graphics.Paint }.getOrNull() }
            return paint?.color ?: android.graphics.Color.WHITE
        }

        listOf(
            "com.nothing.systemui.statusbar.pipeline.mobile.ui.view.NTSignalDrawable",
            "com.android.settingslib.graph.SignalDrawable"
        ).forEach { className ->
            findClass(className, suppressError = true)
                ?.hookMethod("draw")
                ?.parameters(Canvas::class.java)
                ?.suppressError()
                ?.intercept { chain ->
                    if (!useDrawableSignalIcon) return@intercept chain.proceed()

                    val handled = runCatching {
                        val self = chain.thisObject as? Drawable ?: return@runCatching false
                        val canvas = chain.args[0] as? Canvas ?: return@runCatching false
                        val packed = self.level
                        val level = packed and 0xFF
                        val numLevels = (packed ushr 8) and 0xFF
                        val rawBars = (numLevels - 1).takeIf { it in 3..5 } ?: return@runCatching false
                        val bars = if (rawBars == 3) 4 else rawBars
                        val mappedLevel = if (rawBars == 3) {
                            when (level.coerceIn(0, 3)) {
                                0 -> 0
                                1 -> 1
                                2 -> 3
                                else -> 4
                            }
                        } else {
                            level.coerceIn(0, bars)
                        }

                        val state = (packed ushr 16) and 0xFF
                        val showExclamation = state == STATE_CUT
                        val key = (mappedLevel shl 4) or (bars shl 1) or (if (showExclamation) 1 else 0)

                        val drawable = xmlDrawableCache[key] ?: run {
                            val id = xmlResIdCache.getOrPut(key) {
                                val name = buildString {
                                    append("ic_mobile_").append(mappedLevel).append('_').append(bars).append("_bar")
                                    if (showExclamation) append("_error")
                                }
                                mContext.resources.getIdentifier(name, "drawable", SYSTEMUI_PACKAGE)
                            }
                            if (id == 0) return@runCatching false
                            val cs = constantStateCache.getOrPut(id) {
                                mContext.resources.getDrawable(id, mContext.theme).constantState
                                    ?: return@runCatching false
                            }
                            cs.newDrawable(mContext.resources, mContext.theme).mutate().also {
                                xmlDrawableCache[key] = it
                            }
                        }

                        val color = getPaintColorFast(self)
                        drawable.setTint(color)
                        drawable.bounds = self.bounds
                        drawable.draw(canvas)
                        true
                    }.getOrDefault(false)

                    if (handled) null else chain.proceed()
                }
        }

        hookNothingCustomMobileGroupIcon()
    }

    private fun hookNothingCustomMobileGroupIcon() {
        val stackedClass = findClass(STACKED_MOBILE_ICON_CLASS, suppressError = true) ?: return
        stackedClass.declaredMethods
            .filter { it.returnType.name == "com.android.systemui.common.shared.model.Icon\$Resource" }
            .forEach { method ->
                method.runAfter { _, result ->
                    if (!useDrawableSignalIcon || result == null) return@runAfter
                    runCatching {
                        val resId = result.callMethodSilently("getResId") as? Int ?: return@runCatching
                        val targetId = stackedResIdCache.getOrPut(resId) {
                            val entryName = runCatching { mContext.resources.getResourceEntryName(resId) }
                                .getOrNull() ?: return@getOrPut 0
                            val levelMatch = MOBILE_LEVEL_TAIL_REGEX.find(entryName)
                                ?: MOBILE_LEVEL_MID_REGEX.find(entryName)
                                ?: return@getOrPut 0
                            val level = levelMatch.groupValues[1].toIntOrNull() ?: return@getOrPut 0
                            val isError = entryName.contains("error") || entryName.contains("no_internet")
                            val mappedLevel = when (level.coerceIn(0, 4)) {
                                0 -> 0
                                1 -> 1
                                2 -> 3
                                3 -> 4
                                else -> 4
                            }
                            val targetName = buildString {
                                append("ic_mobile_").append(mappedLevel).append("_4_bar")
                                if (isError) append("_error")
                            }
                            mContext.resources.getIdentifier(targetName, "drawable", SYSTEMUI_PACKAGE)
                        }
                        if (targetId != 0) {
                            result.setFieldSilently("res", targetId)
                        }
                    }
                }
            }
    }

    private fun signalHook(
        ownerClass: String,
        naturalSizeSp: (Int) -> Pair<Float, Float>?,
        models: (List<Any?>, Array<Class<*>>) -> List<Any?>?
    ): (XposedInterface.Chain) -> Any? = { chain ->
        pendingSignal.remove()
        if (useDrawableSignalIcon && !hookFailed) {
            preparePendingSignal(chain, ownerClass, naturalSizeSp, models)
        }

        try {
            chain.proceed()
        } finally {
            pendingSignal.remove()
        }
    }

    private fun preparePendingSignal(
        chain: XposedInterface.Chain,
        ownerClass: String,
        naturalSizeSp: (Int) -> Pair<Float, Float>?,
        models: (List<Any?>, Array<Class<*>>) -> List<Any?>?
    ) {
        try {
            val parameterTypes = chain.executable.parameterTypes
            val colorIndex = parameterTypes.indexOfFirst { it == Long::class.javaPrimitiveType }
            if (colorIndex == -1) return

            val signalModels = models(chain.args, parameterTypes) ?: return
            if (signalModels.isEmpty()) return

            val drawables = signalModels.map { model ->
                model?.let { signalDrawableFor(it) } ?: return
            }
            val color = colorToArgb(chain.args[colorIndex] as Long) ?: return

            val bars = signalModels.maxOf {
                (it?.callMethodSilently("getNumberOfLevels") as? Int ?: 5) - 1
            }
            val sizeDp = naturalSizeSp(bars)?.let { (width, height) ->
                val scale = enlargedSignalScale(height)
                if (scale > 1f) spToDp(width) * scale to spToDp(height) * scale else null
            }

            pendingSignal.set(PendingSignal("$ownerClass\$", drawables, color, sizeDp))
        } catch (throwable: Throwable) {
            hookFailed = true
            log(this@ComposeSignalIcon, throwable)
        }
    }

    private fun singleSizeSp(bars: Int): Pair<Float, Float>? {
        val dimensions = staticField(
            MOBILE_ICON_CLASS,
            if (bars == 5) "mobileSignalFiveBarsDimensions" else "mobileSignalFourBarsDimensions"
        ) ?: return null
        val width = dimensions.getFieldSilently("totalWidth") as? Long ?: return null
        val height = staticField(MOBILE_ICON_DIMENSIONS_CLASS, "IconHeightSp") as? Long
            ?: return null
        return textUnitValue(width) to textUnitValue(height)
    }

    private fun stackedSizeSp(bars: Int): Pair<Float, Float>? {
        val width = staticField(
            if (bars == 5) FIVE_BARS_DIMENSIONS_CLASS else FOUR_BARS_DIMENSIONS_CLASS,
            "INSTANCE"
        )?.getFieldSilently("totalWidth") as? Long
            ?: staticField(
                STACKED_MOBILE_ICON_DIMENSIONS_CLASS,
                if (bars == 5) "IconWidthFiveBarsSp" else "IconWidthFourBarsSp"
            ) as? Long
            ?: return null
        val height = staticField(STACKED_MOBILE_ICON_DIMENSIONS_CLASS, "IconHeightSp") as? Long
            ?: return null
        return textUnitValue(width) to textUnitValue(height)
    }

    private fun staticField(className: String, fieldName: String): Any? = try {
        findClass(className, suppressError = true)
            ?.getDeclaredField(fieldName)
            ?.apply { isAccessible = true }
            ?.get(null)
    } catch (_: Throwable) {
        null
    }

    private fun textUnitValue(packed: Long): Float =
        Float.fromBits((packed and 0xFFFFFFFFL).toInt())

    private fun enlargedSignalScale(naturalHeightSp: Float): Float {
        val id = mContext.resources.getIdentifier(
            SIGNAL_SIZE_DIMEN,
            "dimen",
            SYSTEMUI_PACKAGE
        )
        if (id == 0 || naturalHeightSp <= 0f) return 1f

        val metrics = mContext.resources.displayMetrics
        val naturalHeightPx =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, naturalHeightSp, metrics)
        val scale = mContext.resources.getDimension(id) / naturalHeightPx
        return if (scale > 1.01f) scale.coerceAtMost(MAX_SIGNAL_SCALE) else 1f
    }

    private fun spToDp(sp: Float): Float {
        val metrics = mContext.resources.displayMetrics
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics) / metrics.density
    }

    private fun signalDrawableFor(model: Any): Drawable? {
        if (!model.javaClass.name.endsWith(CELLULAR_CLASS_SUFFIX)) return null
        if (model.getFieldSilently("carrierNetworkChange") == true) return null

        val numberOfLevels = model.callMethodSilently("getNumberOfLevels") as? Int ?: return null
        val level = model.callMethodSilently("getLevel") as? Int ?: return null
        val showExclamation =
            model.callMethodSilently("getShowExclamationMark") as? Boolean ?: false

        val rawBars = numberOfLevels - 1
        if (rawBars !in 3..5 || level !in 0..rawBars) return null

        val bars = if (rawBars == 3) 4 else rawBars
        val mappedLevel = if (rawBars == 3) {
            when (level) {
                0 -> 0
                1 -> 1
                2 -> 3
                else -> 4
            }
        } else {
            level
        }

        val name = buildString {
            append("ic_mobile_").append(mappedLevel).append('_').append(bars).append("_bar")
            if (showExclamation) append("_error")
        }

        val id = mContext.resources.getIdentifier(name, "drawable", SYSTEMUI_PACKAGE)
        if (id == 0) return null

        val constantState = constantStateCache.getOrPut(id) {
            mContext.resources.getDrawable(id, mContext.theme).constantState ?: return null
        }

        return constantState.newDrawable(mContext.resources, mContext.theme).mutate()
    }

    private fun drawSignal(drawScope: Any, drawables: List<Drawable>, color: Int) {
        val drawContext = drawScope.callMethodSilently("getDrawContext")
            ?: throw IllegalStateException("DrawScope has no draw context")
        val canvas = nativeCanvasOf(drawContext)
            ?: throw IllegalStateException("Native canvas not found")
        val packedSize = drawContext.javaClass.methods.firstOrNull {
            it.name.startsWith("getSize") && it.parameterTypes.isEmpty()
        }?.invoke(drawContext) as? Long
            ?: throw IllegalStateException("Draw size not found")

        val width = Float.fromBits((packedSize ushr 32).toInt())
        val height = Float.fromBits((packedSize and 0xFFFFFFFFL).toInt())
        if (width <= 0f || height <= 0f) return

        val rowHeight = height / drawables.size

        drawables.forEachIndexed { row, drawable ->
            val intrinsicWidth = drawable.intrinsicWidth.takeIf { it > 0 }?.toFloat() ?: width
            val intrinsicHeight =
                drawable.intrinsicHeight.takeIf { it > 0 }?.toFloat() ?: rowHeight
            val scale = minOf(width / intrinsicWidth, rowHeight / intrinsicHeight)
            val drawWidth = intrinsicWidth * scale
            val drawHeight = intrinsicHeight * scale
            val left = ((width - drawWidth) / 2f).toInt()
            val top = (rowHeight * row + (rowHeight - drawHeight) / 2f).toInt()

            drawable.setTint(color)
            drawable.setBounds(left, top, left + drawWidth.toInt(), top + drawHeight.toInt())
            drawable.draw(canvas)
        }
    }

    private fun nativeCanvasOf(drawContext: Any): Canvas? {
        val composeCanvas = drawContext.callMethodSilently("getCanvas") ?: return null
        return composeCanvas.javaClass.declaredFields
            .firstOrNull { it.type == Canvas::class.java }
            ?.apply { isAccessible = true }
            ?.get(composeCanvas) as? Canvas
    }

    private fun colorToArgb(color: Long): Int? = try {
        toArgbMethod?.invoke(null, color) as? Int ?: (color ushr 32).toInt()
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val MOBILE_ICON_CLASS =
            "$SYSTEMUI_PACKAGE.statusbar.pipeline.mobile.ui.compose.MobileIconKt"
        private const val STACKED_MOBILE_ICON_CLASS =
            "$SYSTEMUI_PACKAGE.statusbar.pipeline.shared.ui.composable.StackedMobileIconKt"
        private const val MOBILE_ICON_DIMENSIONS_CLASS =
            "$SYSTEMUI_PACKAGE.statusbar.pipeline.mobile.ui.compose.MobileIconDimensions"
        private const val STACKED_MOBILE_ICON_DIMENSIONS_CLASS =
            "$SYSTEMUI_PACKAGE.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions"
        private const val FIVE_BARS_DIMENSIONS_CLASS =
            "$SYSTEMUI_PACKAGE.statusbar.pipeline.shared.ui.composable.FiveBarsDimensions"
        private const val FOUR_BARS_DIMENSIONS_CLASS =
            "$SYSTEMUI_PACKAGE.statusbar.pipeline.shared.ui.composable.FourBarsDimensions"
        private const val SIZE_KT_CLASS = "androidx.compose.foundation.layout.SizeKt"
        private const val SIGNAL_SIZE_DIMEN = "status_bar_mobile_signal_size_updated"
        private const val MAX_SIGNAL_SCALE = 2f
        private const val CANVAS_KT_CLASS = "androidx.compose.foundation.CanvasKt"
        private const val FUNCTION1_CLASS = "kotlin.jvm.functions.Function1"
        private const val COLOR_KT_CLASS = "androidx.compose.ui.graphics.ColorKt"
        private const val CELLULAR_MODEL_SUFFIX = "SignalIconModel\$CellularTypeIconModel"
        private const val CELLULAR_CLASS_SUFFIX = "\$CellularTypeIconModel\$Cellular"
        private const val DUAL_SIM_SUFFIX = ".mobile.ui.model.DualSim"
        private const val STATE_CUT = 2
        private val MOBILE_LEVEL_TAIL_REGEX = Regex("(\\d+)(?:_(?:4|5)_bar)?(?:_error)?$")
        private val MOBILE_LEVEL_MID_REGEX = Regex("_(\\d+)_")
    }
}
