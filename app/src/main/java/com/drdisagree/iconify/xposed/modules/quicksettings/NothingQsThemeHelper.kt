package com.drdisagree.iconify.xposed.modules.quicksettings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.toColorInt
import com.drdisagree.iconify.xposed.ModPack
import com.drdisagree.iconify.xposed.core.compose.ComposeToolkit
import com.drdisagree.iconify.xposed.core.hook.argsCopy
import com.drdisagree.iconify.xposed.core.hook.hookMethod
import com.drdisagree.iconify.xposed.core.hook.hookMethodMatchPattern
import com.drdisagree.iconify.xposed.core.log.log
import com.drdisagree.iconify.xposed.core.reflect.findClass
import java.lang.reflect.Method
import java.util.WeakHashMap

internal class NothingQsThemeHelper(
    private val context: Context,
    private val owner: ModPack
) {

    @Volatile
    private var customQsTheme = false
    @Volatile
    private var activeTileGradient = false
    @Volatile
    private var activeBgInt = Color.WHITE
    @Volatile
    private var activeGradEndInt = Color.WHITE
    @Volatile
    private var activeIconInt = Color.WHITE
    @Volatile
    private var inactiveBgInt = Color.WHITE
    @Volatile
    private var inactiveIconInt = Color.WHITE
    @Volatile
    private var inactiveIconComposeColor: Long = ComposeToolkit.colorOf(Color.WHITE)
    @Volatile
    private var activeTileCornerOffset = 0f
    @Volatile
    private var inactiveTileCornerOffset = 0f

    private var nothingTileActiveDrawer: Any? = null
    private var nothingTileInactiveDrawer: Any? = null
    private val currentTileActive = ThreadLocal<Boolean?>()
    private val nothingTileActiveModCache = WeakHashMap<Any, Any>()
    private val nothingTileInactiveModCache = WeakHashMap<Any, Any>()
    private val nothingTileRect = RectF()
    private val nothingTilePath = Path()
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var cachedDensityBits = 0
    private val activeGradShaderCache = HashMap<Long, LinearGradient>(8)
    private val activeCushionShaderCache = HashMap<Int, LinearGradient>(8)
    private val inactiveCushionShaderCache = HashMap<Int, LinearGradient>(8)
    private val layoutDirMethodCache = HashMap<Class<*>, Method?>(4)

    fun updatePrefs(
        customQsTheme: Boolean,
        activeTileGradient: Boolean,
        activeBgHex: String,
        activeGradEndHex: String,
        activeIconHex: String,
        inactiveBgHex: String,
        inactiveIconHex: String,
        activeTileCornerOffset: Float,
        inactiveTileCornerOffset: Float
    ) {
        this.customQsTheme = customQsTheme
        this.activeTileGradient = activeTileGradient
        this.activeBgInt = parseColorSafe(activeBgHex, Color.WHITE)
        this.activeGradEndInt = parseColorSafe(activeGradEndHex, activeBgInt)
        this.activeIconInt = parseColorSafe(activeIconHex, Color.WHITE)
        this.inactiveBgInt = parseColorSafe(inactiveBgHex, Color.WHITE)
        this.inactiveIconInt = parseColorSafe(inactiveIconHex, Color.WHITE)
        this.inactiveIconComposeColor = ComposeToolkit.colorOf(this.inactiveIconInt)
        this.activeTileCornerOffset = activeTileCornerOffset
        this.inactiveTileCornerOffset = inactiveTileCornerOffset

        synchronized(this) {
            nothingTileActiveModCache.clear()
            nothingTileInactiveModCache.clear()
            activeGradShaderCache.clear()
            activeCushionShaderCache.clear()
            inactiveCushionShaderCache.clear()
        }
    }

    fun install(
        drawBehindMethodProvider: () -> Method?,
        toArgbMethodProvider: () -> Method?,
        tileModifierToOriginal: WeakHashMap<Any, Any>,
        nativeCanvasOf: (Any) -> Canvas?,
        drawSizeOf: (Any) -> Long?,
        drawProxy: ((Any) -> Unit) -> Any?
    ) {
        findClass(
            "com.nothing.systemui.qs.workspace.workspace.QSTileOuterShellKt",
            suppressError = true
        )
            .hookMethodMatchPattern("QSTileOuterShell-.*")
            .suppressError()
            .intercept { chain ->
                if (!customQsTheme) return@intercept chain.proceed()

                val args = chain.argsCopy()
                val prevActive = currentTileActive.get()
                var resolvedActive: Boolean? = null

                runCatching {
                    val method = chain.executable as Method
                    val types = method.parameterTypes
                    val longIndices = types.indices.filter { types[it] == Long::class.javaPrimitiveType }
                    val modifierIndex = types.indexOfFirst { it.name == COMPOSE_MODIFIER_CLASS }
                    if (longIndices.size < 2 || modifierIndex == -1) return@runCatching

                    val rawModifier = args[modifierIndex]
                    val modifier = rawModifier
                        ?.takeUnless { ComposeToolkit.isDefaultArg(method, args, modifierIndex) }
                        ?: ComposeToolkit.emptyModifier
                        ?: return@runCatching
                    val original = tileModifierToOriginal[modifier] ?: modifier
                    args[modifierIndex] = original

                    val toArgbMethod = toArgbMethodProvider()
                    val origBgComposeColor = args[longIndices[0]] as? Long ?: return@runCatching
                    val origBgArgb = toArgbMethod?.invoke(null, origBgComposeColor) as? Int ?: 0
                    val origContentComposeColor = args[longIndices[1]] as? Long ?: 0L
                    val origContentArgb = toArgbMethod?.invoke(null, origContentComposeColor) as? Int ?: 0
                    val hasOpaqueDarkContent = Color.alpha(origContentArgb) == 0 ||
                            (Color.alpha(origContentArgb) >= 200 && Color.luminance(origContentArgb) < 0.5f)
                    val isActive = Color.alpha(origBgArgb) >= 230 &&
                            Color.luminance(origBgArgb) > 0.65f &&
                            hasOpaqueDarkContent
                    resolvedActive = isActive

                    val bgInt = if (isActive) activeBgInt else inactiveBgInt
                    val contentInt = if (isActive) activeIconInt else inactiveIconInt
                    args[longIndices[1]] = ComposeToolkit.colorOf(contentInt)

                    if (activeTileGradient) {
                        args[longIndices[0]] = ComposeToolkit.colorOf(0)
                        val cachedWrapped = synchronized(this) {
                            (if (isActive) nothingTileActiveModCache else nothingTileInactiveModCache)[original]
                        }
                        if (cachedWrapped != null) {
                            args[modifierIndex] = cachedWrapped
                            ComposeToolkit.clearDefaultBit(method, args, modifierIndex)
                        } else {
                            val drawer = if (isActive) {
                                nothingTileActiveDrawer ?: drawProxy { drawScope ->
                                    drawNothingTileBackground(drawScope, true, nativeCanvasOf, drawSizeOf)
                                }?.also { nothingTileActiveDrawer = it }
                            } else {
                                nothingTileInactiveDrawer ?: drawProxy { drawScope ->
                                    drawNothingTileBackground(drawScope, false, nativeCanvasOf, drawSizeOf)
                                }?.also { nothingTileInactiveDrawer = it }
                            } ?: return@runCatching

                            drawBehindMethodProvider()?.invoke(null, original, drawer)?.let { wrapped ->
                                synchronized(this) {
                                    tileModifierToOriginal[wrapped] = original
                                    (if (isActive) nothingTileActiveModCache else nothingTileInactiveModCache)[original] = wrapped
                                }
                                args[modifierIndex] = wrapped
                                ComposeToolkit.clearDefaultBit(method, args, modifierIndex)
                            }
                        }
                    } else {
                        args[longIndices[0]] = ComposeToolkit.colorOf(bgInt)
                    }
                }

                if (resolvedActive != null) {
                    currentTileActive.set(resolvedActive)
                }
                try {
                    chain.proceed(args)
                } finally {
                    if (prevActive == null) {
                        currentTileActive.remove()
                    } else {
                        currentTileActive.set(prevActive)
                    }
                }
            }

        val tileBodyClass = findClass(
            "com.nothing.systemui.qs.workspace.workspace.TileBodyKt",
            suppressError = true
        ) ?: return

        tileBodyClass
            .hookMethodMatchPattern("IconDisc-.*")
            .suppressError()
            .intercept { chain ->
                if (!customQsTheme) return@intercept chain.proceed()
                val args = chain.argsCopy()
                runCatching {
                    val colorIndex = (chain.executable as Method).parameterTypes
                        .indexOfFirst { it == Long::class.javaPrimitiveType }
                    if (colorIndex != -1) {
                        args[colorIndex] = ComposeToolkit.colorOf(0)
                    }
                }
                chain.proceed(args)
            }

        tileBodyClass
            .declaredMethods
            .filter { method ->
                !method.name.startsWith("IconDisc-") &&
                        !method.name.endsWith("\$default") &&
                        method.parameterTypes.any { it.name == COMPOSER_CLASS } &&
                        method.parameterTypes.any { it == Long::class.javaPrimitiveType }
            }
            .map { it.name }
            .distinct()
            .forEach { methodName ->
                tileBodyClass
                    .hookMethod(methodName)
                    .suppressError()
                    .intercept { chain ->
                        if (!customQsTheme || currentTileActive.get() == true) {
                            return@intercept chain.proceed()
                        }
                        val args = chain.argsCopy()
                        runCatching {
                            val method = chain.executable as Method
                            val types = method.parameterTypes
                            val toArgbMethod = toArgbMethodProvider() ?: return@runCatching
                            val replacement = inactiveIconComposeColor
                            for (i in types.indices) {
                                if (types[i] != Long::class.javaPrimitiveType) continue
                                if (ComposeToolkit.isDefaultArg(method, args, i)) continue
                                val raw = args[i] as? Long ?: continue
                                if (raw == 0L || (raw and 0xFFFFFFFFL) != 0L) continue
                                val argb = toArgbMethod.invoke(null, raw) as? Int ?: continue
                                if (Color.alpha(argb) == 0) continue
                                val r = Color.red(argb)
                                val g = Color.green(argb)
                                val b = Color.blue(argb)
                                val spread = maxOf(r, g, b) - minOf(r, g, b)
                                val lum = Color.luminance(argb)
                                if (spread < 35 && lum in 0.25f..0.85f) {
                                    args[i] = replacement
                                }
                            }
                        }
                        chain.proceed(args)
                    }
            }
    }

    private fun drawNothingTileBackground(
        drawScope: Any,
        isActive: Boolean,
        nativeCanvasOf: (Any) -> Canvas?,
        drawSizeOf: (Any) -> Long?
    ) {
        try {
            val canvas = nativeCanvasOf(drawScope) ?: return
            val packedSize = drawSizeOf(drawScope) ?: return
            val width = Float.fromBits((packedSize ushr 32).toInt())
            val height = Float.fromBits((packedSize and 0xFFFFFFFFL).toInt())
            if (width <= 0f || height <= 0f) return

            val density = context.resources.displayMetrics.density
            val densityBits = density.toRawBits()
            if (densityBits != cachedDensityBits) {
                synchronized(this) {
                    if (densityBits != cachedDensityBits) {
                        activeGradShaderCache.clear()
                        activeCushionShaderCache.clear()
                        inactiveCushionShaderCache.clear()
                        cachedDensityBits = densityBits
                    }
                }
            }

            val insetPx = 5.5f * density
            nothingTileRect.set(insetPx, insetPx, width - insetPx, height - insetPx)
            if (nothingTileRect.width() <= 0f || nothingTileRect.height() <= 0f) return

            val maxRadius = minOf(nothingTileRect.width(), nothingTileRect.height()) / 2f
            val offset = if (activeTileCornerOffset != 0f) activeTileCornerOffset else inactiveTileCornerOffset
            val radiusPx = (maxRadius + offset * density).coerceIn(4f * density, maxRadius)
            nothingTilePath.reset()
            nothingTilePath.addRoundRect(nothingTileRect, radiusPx, radiusPx, Path.Direction.CW)

            val isRtl = isRtlLayoutDirection(drawScope)
            if (isActive) {
                val gradKey = (width.toRawBits().toLong() shl 1) or (if (isRtl) 1L else 0L)
                val gradShader = synchronized(this) {
                    activeGradShaderCache[gradKey] ?: run {
                        if (activeGradShaderCache.size >= MAX_SHADER_CACHE_SIZE) {
                            activeGradShaderCache.clear()
                        }
                        LinearGradient(
                            if (isRtl) nothingTileRect.right else nothingTileRect.left, nothingTileRect.top,
                            if (isRtl) nothingTileRect.left else nothingTileRect.right, nothingTileRect.top,
                            activeBgInt,
                            activeGradEndInt,
                            Shader.TileMode.CLAMP
                        ).also { activeGradShaderCache[gradKey] = it }
                    }
                }
                tilePaint.shader = gradShader
                tilePaint.alpha = 255
            } else {
                tilePaint.shader = null
                tilePaint.color = inactiveBgInt
            }
            canvas.drawPath(nothingTilePath, tilePaint)

            // Cushion ("подушечка") highlight/shadow shading
            val heightKey = height.toRawBits()
            val cushionShader = synchronized(this) {
                val cache = if (isActive) activeCushionShaderCache else inactiveCushionShaderCache
                cache[heightKey] ?: run {
                    if (cache.size >= MAX_SHADER_CACHE_SIZE) {
                        cache.clear()
                    }
                    LinearGradient(
                        nothingTileRect.left, nothingTileRect.top, nothingTileRect.left, nothingTileRect.bottom,
                        if (isActive) ACTIVE_CUSHION_COLORS else INACTIVE_CUSHION_COLORS,
                        CUSHION_POSITIONS,
                        Shader.TileMode.CLAMP
                    ).also { cache[heightKey] = it }
                }
            }
            tilePaint.shader = cushionShader
            tilePaint.alpha = 255
            canvas.drawPath(nothingTilePath, tilePaint)
            tilePaint.shader = null
        } catch (throwable: Throwable) {
            log(owner, "Nothing tile gradient failed: $throwable")
        }
    }

    private fun isRtlLayoutDirection(drawScope: Any): Boolean {
        val cls = drawScope.javaClass
        val method = if (layoutDirMethodCache.containsKey(cls)) {
            layoutDirMethodCache[cls]
        } else {
            val found = runCatching { cls.getMethod("getLayoutDirection") }.getOrNull()
            layoutDirMethodCache[cls] = found
            found
        }
        return runCatching { method?.invoke(drawScope)?.toString() == "Rtl" }.getOrDefault(false)
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int =
        runCatching { hex.toColorInt() }.getOrDefault(fallback)

    companion object {
        private const val COMPOSER_CLASS = "androidx.compose.runtime.Composer"
        private const val COMPOSE_MODIFIER_CLASS = "androidx.compose.ui.Modifier"
        private const val MAX_SHADER_CACHE_SIZE = 32
        private val ACTIVE_CUSHION_COLORS = intArrayOf(0x33FFFFFF, 0x00000000, 0x26000000)
        private val INACTIVE_CUSHION_COLORS = intArrayOf(0x1AFFFFFF, 0x00000000, 0x12000000)
        private val CUSHION_POSITIONS = floatArrayOf(0f, 0.5f, 1f)
    }
}
