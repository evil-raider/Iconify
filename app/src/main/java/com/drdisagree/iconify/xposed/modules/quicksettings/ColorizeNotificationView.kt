package com.drdisagree.iconify.xposed.modules.quicksettings

import android.annotation.SuppressLint
import android.app.Notification
import android.app.WallpaperColors
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.graphics.drawable.toDrawable
import com.drdisagree.iconify.data.common.Const.FRAMEWORK_PACKAGE
import com.drdisagree.iconify.data.common.Const.SYSTEMUI_PACKAGE
import com.drdisagree.iconify.data.keys.XposedKey
import com.drdisagree.iconify.xposed.ModPack
import com.drdisagree.iconify.xposed.core.PackageParam
import com.drdisagree.iconify.xposed.core.hook.hookConstructor
import com.drdisagree.iconify.xposed.core.hook.hookMethod
import com.drdisagree.iconify.xposed.core.hook.hookMethodMatchPattern
import com.drdisagree.iconify.xposed.core.log.log
import com.drdisagree.iconify.xposed.core.reflect.callMethod
import com.drdisagree.iconify.xposed.core.reflect.callMethodSilently
import com.drdisagree.iconify.xposed.core.reflect.createInstance
import com.drdisagree.iconify.xposed.core.reflect.findClass
import com.drdisagree.iconify.xposed.core.reflect.getAnyField
import com.drdisagree.iconify.xposed.core.reflect.getExtraField
import com.drdisagree.iconify.xposed.core.reflect.getExtraFieldSilently
import com.drdisagree.iconify.xposed.core.reflect.getField
import com.drdisagree.iconify.xposed.core.reflect.getFieldSilently
import com.drdisagree.iconify.xposed.core.reflect.isMethodAvailable
import com.drdisagree.iconify.xposed.core.reflect.setExtraField
import com.drdisagree.iconify.xposed.core.reflect.setFieldSilently
import com.drdisagree.iconify.xposed.modules.extras.callbacks.ConfigurationCallback
import com.drdisagree.iconify.xposed.utils.XPrefs.Xprefs
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.score.Score
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

@SuppressLint("DiscouragedApi")
@Suppress("deprecation", "UNCHECKED_CAST")
class ColorizeNotificationView(context: Context) : ModPack(context) {

    @Volatile
    private var coloredNotificationView = false
    @Volatile
    private var coloredNotificationAlternativeColor = false
    @Volatile
    private var titleResId = 0
    @Volatile
    private var subTextResId = 0
    private var schemeStyle: Any = 6
    private val pkgColorCache = ConcurrentHashMap<String, Int>()

    override fun updatePrefs(vararg key: String) {
        Xprefs.apply {
            coloredNotificationView = getBoolean(XposedKey.COLORED_NOTIFICATION_VIEW)
            coloredNotificationAlternativeColor =
                getBoolean(XposedKey.COLORED_NOTIFICATION_VIEW_ALTERNATIVE)
        }
        pkgColorCache.clear()
    }

    override fun handleLoadPackage(packageParam: PackageParam) {
        runCatching {
            ConfigurationCallback.getInstance().registerConfigListener(
                object : ConfigurationCallback.ConfigurationListener {
                    override fun onThemeChanged() {
                        pkgColorCache.clear()
                    }
                }
            )
        }

        val colorSchemeClass = findClass("$SYSTEMUI_PACKAGE.monet.ColorScheme")
        val monetStyleClass = findClass(
            "$SYSTEMUI_PACKAGE.monet.Style",
            suppressError = true
        )
        val notificationBuilderClass = findClass($$"android.app.Notification$Builder")
        val notificationEntryClass =
            findClass("$SYSTEMUI_PACKAGE.statusbar.notification.collection.NotificationEntry")
        val notificationBackgroundViewClass =
            findClass("$SYSTEMUI_PACKAGE.statusbar.notification.row.NotificationBackgroundView")
        val notificationViewWrapperClass =
            findClass("$SYSTEMUI_PACKAGE.statusbar.notification.row.wrapper.NotificationViewWrapper")
        val notificationContentViewClass =
            findClass("$SYSTEMUI_PACKAGE.statusbar.notification.row.NotificationContentView")
        val notificationContentInflaterClass = findClass(
            "$SYSTEMUI_PACKAGE.statusbar.notification.row.NotificationContentInflater",
            suppressError = true
        )

        try {
            val styles: Array<out Any>? = monetStyleClass?.getEnumConstants()
            if (styles != null) {
                for (style in styles) {
                    if (style.toString().contains("CONTENT")) {
                        schemeStyle = style
                        break
                    }
                }
            }
        } catch (_: Throwable) {
            // Android 16+ uses integer style constants where 6 = CONTENT
            schemeStyle = 6
        }

        fun Notification.applyCachedExtraColorsToBuilder(
            builder: Notification.Builder,
            semiTransparentBg: Boolean
        ) {
            val mParams = builder.getField("mParams")
            mParams.callMethod("reset")
            builder.callMethod("getColors", mParams)

            val mColors = builder.getField("mColors")
            COLOR_FIELDS.forEach { fieldName ->
                val value = if (fieldName == "mBackgroundColor") {
                    if (semiTransparentBg) {
                        (getExtraFieldSilently("mNotifyBackgroundColor") as? Int)?.withSemiTransparency()
                    } else {
                        getExtraFieldSilently("mNotifyBackgroundColorOpaque") as? Int
                            ?: getExtraFieldSilently("mNotifyBackgroundColor") as? Int
                    }
                } else {
                    getExtraFieldSilently(fieldName)
                }
                if (value != null) {
                    mColors.setFieldSilently(fieldName, value)
                }
            }
        }

        fun Notification.initializeColors(
            builder: Notification.Builder,
            packageContext: Context
        ) {
            if (callMethod("isColorized") as Boolean) return
            if (callMethod("isMediaNotification") as Boolean) return

            val applicationInfo = extras.getParcelable<ApplicationInfo>("android.appInfo") ?: return
            val pkgName = applicationInfo.packageName

            if (pkgName == FRAMEWORK_PACKAGE) return

            val fallbackColor = mContext.resources.getColor(
                mContext.resources.getIdentifier(
                    "android:color/system_accent1_600",
                    "color",
                    mContext.packageName
                ), mContext.theme
            )
            val altMode = coloredNotificationAlternativeColor
            val darkTheme = packageContext.resources.configuration.isNightModeActive
            val sig = "$pkgName|$darkTheme|$altMode|$fallbackColor"

            builder.callMethod("makeNotificationGroupHeader")

            if (getExtraFieldSilently("mColorizeSig") == sig &&
                getExtraFieldSilently("mPrimaryTextColor") != null
            ) {
                applyCachedExtraColorsToBuilder(builder, semiTransparentBg = false)
                return
            }

            var wallpaperColors: WallpaperColors? = null
            val cacheKey = "$pkgName|$altMode|$fallbackColor"
            val cachedPrimary = pkgColorCache[cacheKey]
            val primaryColor: Int = if (cachedPrimary != null) {
                cachedPrimary
            } else {
                val packageManager = packageContext.packageManager
                val notifyIcon = try {
                    packageManager.getApplicationIcon(pkgName)
                } catch (_: Throwable) {
                    fallbackColor.toDrawable()
                }

                val computed = if (!altMode) {
                    // Default: use WallpaperColors dominant/secondary color from the app icon
                    val wc = WallpaperColors.fromDrawable(notifyIcon)
                    wallpaperColors = wc
                    var color = wc.primaryColor.toArgb()

                    if (Color.luminance(color) > 0.9) {
                        wc.secondaryColor?.let {
                            color = it.toArgb()
                        }
                    }
                    color
                } else {
                    // Alternative: extract color via Monet QuantizerCelebi + Score
                    val bitmap = notifyIcon.drawableToBitmap()
                    val width = bitmap.width
                    val height = bitmap.height
                    val pixels = IntArray(width * height)
                    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                    val quantized = QuantizerCelebi.quantize(pixels, 25)
                    val scored = Score.score(quantized).firstOrNull()
                    if (
                        scored == null ||
                        (scored == SCORE_GOOGLE_BLUE && !hasBlueHue(quantized))
                    ) {
                        fallbackColor
                    } else {
                        scored
                    }
                }
                if (pkgColorCache.size >= MAX_PKG_COLOR_CACHE_SIZE) {
                    pkgColorCache.clear()
                }
                pkgColorCache[cacheKey] = computed
                computed
            }

            fun resolveWallpaperColors(): WallpaperColors =
                wallpaperColors ?: WallpaperColors.fromDrawable(primaryColor.toDrawable()).also {
                    wallpaperColors = it
                }

            val colorScheme = runCatching {
                colorSchemeClass.createInstance(
                    primaryColor,
                    darkTheme,
                    schemeStyle
                )
            }.getOrElse {
                runCatching {
                    colorSchemeClass.createInstance(
                        primaryColor,
                        darkTheme,
                        6 // CONTENT style is 6 on Android 16+
                    )
                }.getOrElse {
                    runCatching {
                        colorSchemeClass.createInstance(
                            resolveWallpaperColors(),
                            darkTheme,
                            schemeStyle
                        )
                    }.getOrElse {
                        runCatching {
                            colorSchemeClass.createInstance(
                                resolveWallpaperColors(),
                                darkTheme,
                                6
                            )
                        }.getOrElse {
                            runCatching {
                                // Android 13
                                colorSchemeClass.createInstance(
                                    resolveWallpaperColors(),
                                    schemeStyle
                                )
                            }.getOrElse {
                                // Android 13
                                colorSchemeClass.createInstance(
                                    resolveWallpaperColors(),
                                    6
                                )
                            }
                        }
                    }
                }
            }

            val paletteAccent1 = colorScheme.getAnyField("accent1", "mAccent1")
            val paletteAccent2 = colorScheme.getAnyField("accent2", "mAccent2")
            val paletteAccent3 = colorScheme.getAnyField("accent3", "mAccent3")
            val paletteNeutral1 = colorScheme.getAnyField("neutral1", "mNeutral1")
            val paletteNeutral2 = colorScheme.getAnyField("neutral2", "mNeutral2")

            val accent1 = (paletteAccent1.getFieldSilently("allShades")
                ?: paletteAccent1) as List<Int>
            val accent2 = (paletteAccent2.getFieldSilently("allShades")
                ?: paletteAccent2) as List<Int>
            val accent3 = (paletteAccent3.getFieldSilently("allShades")
                ?: paletteAccent3) as List<Int>
            val neutral1 = (paletteNeutral1.getFieldSilently("allShades")
                ?: paletteNeutral1) as List<Int>
            val neutral2 = (paletteNeutral2.getFieldSilently("allShades")
                ?: paletteNeutral2) as List<Int>

            val bgColor = accent1[if (darkTheme) 10 else 2]
            val bgColorInverse = (if (darkTheme) 0xFFFFFFFF else 0xFF000000).toInt()
            val mParams = builder.getField("mParams")

            mParams.callMethod("reset")
            builder.callMethod("getColors", mParams)

            val mColors = builder.getField("mColors")
            val mProtectionColor = ColorUtils.blendARGB(bgColor, bgColorInverse, 0.15f)
            val mPrimaryTextColor = neutral1[if (darkTheme) 1 else 11]
            val mSecondaryTextColor = neutral2[if (darkTheme) 2 else 10]
            val mPrimaryAccentColor = accent1[if (darkTheme) 3 else 8]
            val mSecondaryAccentColor = accent2[if (darkTheme) 3 else 8]
            val mTertiaryAccentColor = accent3[if (darkTheme) 3 else 8]
            val mOnTertiaryAccentTextColor = accent3[if (darkTheme) 10 else 1]
            val mTertiaryFixedDimAccentColor = accent3[4]
            val mOnTertiaryFixedAccentTextColor = accent3[10]

            mapOf(
                "mBackgroundColor" to bgColor,
                "mProtectionColor" to mProtectionColor,
                "mPrimaryTextColor" to mPrimaryTextColor,
                "mSecondaryTextColor" to mSecondaryTextColor,
                "mPrimaryAccentColor" to mPrimaryAccentColor,
                "mSecondaryAccentColor" to mSecondaryAccentColor,
                "mTertiaryAccentColor" to mTertiaryAccentColor,
                "mOnTertiaryAccentTextColor" to mOnTertiaryAccentTextColor,
                "mTertiaryFixedDimAccentColor" to mTertiaryFixedDimAccentColor,
                "mOnTertiaryFixedAccentTextColor" to mOnTertiaryFixedAccentTextColor,
                "mTextColor" to mPrimaryTextColor
            ).forEach { (fieldName, value) ->
                mColors.setFieldSilently(fieldName, value)

                if (fieldName == "mBackgroundColor") {
                    setExtraField("mNotifyBackgroundColorOpaque", value)
                    setExtraField("mNotifyBackgroundColor", value.withSemiTransparency())
                } else {
                    setExtraField(fieldName, value)
                }
            }
            setExtraField("mColorizeSig", sig)
        }

        fun Notification.setTextColor(
            inflationProgress: Any,
            packageContext: Context = mContext
        ) {
            if (callMethod("isMediaNotification") as Boolean) return

            if (titleResId == 0) {
                titleResId = packageContext.resources.getIdentifier(
                    "notification_title",
                    "id",
                    SYSTEMUI_PACKAGE
                )
                subTextResId = packageContext.resources.getIdentifier(
                    "notification_text",
                    "id",
                    SYSTEMUI_PACKAGE
                )
            }

            val primaryText = getExtraFieldSilently("mPrimaryTextColor") as? Int ?: return
            val secondaryText = getExtraFieldSilently("mSecondaryTextColor") as? Int ?: return
            if (titleResId == 0) return

            val newRemoteViews = inflationProgress.getFieldSilently("remoteViews")

            fun applyToRemoteViews(baseContent: RemoteViews?) {
                if (baseContent == null) return
                baseContent.setTextColor(titleResId, primaryText)
                if (subTextResId != 0) {
                    baseContent.setTextColor(subTextResId, secondaryText)
                }
            }

            if (newRemoteViews != null) {
                listOf("contracted", "expanded", "headsUp", "public").forEach { field ->
                    applyToRemoteViews(newRemoteViews.getFieldSilently(field) as? RemoteViews)
                }
            } else {
                listOf(
                    "newPublicView",
                    "newContentView",
                    "newExpandedView",
                    "newHeadsUpView"
                ).forEach { contentType ->
                    applyToRemoteViews(inflationProgress.getFieldSilently(contentType) as? RemoteViews)
                }
            }
        }

        notificationBuilderClass
            .hookConstructor()
            .parameters(
                Context::class.java,
                Notification::class.java
            )
            .runAfter { chain, _ ->
                if (!coloredNotificationView) return@runAfter

                runCatching {
                    val context = chain.args[0] as Context
                    val notification = chain.args[1] as? Notification ?: return@runCatching
                    val builder = chain.thisObject as Notification.Builder

                    notification.initializeColors(builder, context)

                    if (notification.getExtraFieldSilently("mPrimaryTextColor") != null) {
                        notification.applyCachedExtraColorsToBuilder(builder, semiTransparentBg = true)
                    }
                }
            }

        val rowContentBindStageAnonymousClass =
            findClass($$"$$SYSTEMUI_PACKAGE.statusbar.notification.row.RowContentBindStage$1")

        rowContentBindStageAnonymousClass
            .hookMethodMatchPattern("onAsyncInflationFinished.*")
            .runAfter { chain, _ ->
                if (!coloredNotificationView) return@runAfter

                runCatching {
                    var entryFieldName: String? = null

                    for (field in chain.thisObject.javaClass.declaredFields) {
                        if (notificationEntryClass!!.isAssignableFrom(field.type)) {
                            entryFieldName = field.name
                            break
                        }
                    }

                    if (entryFieldName == null) {
                        log(
                            this@ColorizeNotificationView,
                            "Could not find NotificationEntry field"
                        )
                        return@runCatching
                    }

                    val mEntry = chain.thisObject.getFieldSilently(entryFieldName)
                        ?: return@runCatching
                    val expandableNotificationRow = mEntry.getFieldSilently("row")
                        ?: return@runCatching

                    val mSbn = mEntry.getField("mSbn")
                    val notification = mSbn.callMethod("getNotification") as Notification

                    val overflowColor = notification.getExtraFieldSilently("mSecondaryTextColor")
                    if (overflowColor != null) {
                        expandableNotificationRow.setFieldSilently("mNotificationColor", overflowColor)
                    }

                    val mNotifyBackgroundColor =
                        notification.getExtraFieldSilently("mNotifyBackgroundColor")
                            ?: return@runCatching

                    val mCurrentBackgroundTint = try {
                        expandableNotificationRow.callMethod("getCurrentBackgroundTint")
                    } catch (_: Throwable) {
                        expandableNotificationRow.getField("mCurrentBackgroundTint")
                    } as Int

                    val calculatedBg = expandableNotificationRow
                        .callMethodSilently("calculateBgColor", true, true) as? Int
                        ?: mCurrentBackgroundTint
                    val usesTransparentBackground = calculatedBg.hasTransparency()
                    val bgColor = (mNotifyBackgroundColor as Int)
                        .withSemiTransparency(isSemiTransparent = usesTransparentBackground)

                    if (mCurrentBackgroundTint == bgColor) return@runCatching

                    expandableNotificationRow.callMethodSilently("setBackgroundTintColor", bgColor)
                    expandableNotificationRow.setFieldSilently("mCurrentBackgroundTint", bgColor)

                    val notificationBackgroundView = expandableNotificationRow.getField(
                        "mBackgroundNormal"
                    ) as View

                    val bgDrawable = notificationBackgroundView.getFieldSilently(
                        "mBackground"
                    ) as? Drawable

                    if (bgDrawable != null) {
                        // Blur drawable support
                        if (bgDrawable is LayerDrawable && bgDrawable.numberOfLayers > 2 &&
                            bgDrawable.getDrawable(2)::class.java.simpleName.contains("BackgroundBlurDrawable")
                        ) {
                            bgDrawable.getDrawable(2).callMethod("setColor", bgColor)
                        } else if (bgDrawable is LayerDrawable && bgDrawable.numberOfLayers > 2) {
                            if (bgDrawable.numberOfLayers == 3) {
                                bgDrawable.getDrawable(2)?.let { layer ->
                                    DrawableCompat.setTint(layer.mutate(), bgColor)
                                }
                            } else {
                                var tintedAny = false
                                for (i in 3 until bgDrawable.numberOfLayers) {
                                    val layer = bgDrawable.getDrawable(i)
                                    if (layer is android.graphics.drawable.GradientDrawable && layer.colors == null) {
                                        DrawableCompat.setTint(layer.mutate(), bgColor)
                                        tintedAny = true
                                    }
                                }
                                if (!tintedAny) {
                                    bgDrawable.getDrawable(bgDrawable.numberOfLayers - 1)?.let { layer ->
                                        DrawableCompat.setTint(layer.mutate(), bgColor)
                                    }
                                }
                            }
                        } else {
                            DrawableCompat.setTint(bgDrawable, bgColor)
                        }
                    }

                    notificationBackgroundView.setFieldSilently("mTintColor", bgColor)

                    notificationBackgroundView.post {
                        notificationBackgroundView.invalidate()
                    }
                }
            }

        notificationBackgroundViewClass
            .hookMethod("setTint")
            .suppressError()
            .parameters(Int::class.javaPrimitiveType)
            .intercept { chain ->
                if (!coloredNotificationView) return@intercept chain.proceed()

                if (chain.args[0] as Int == 0) {
                    return@intercept null
                }

                chain.proceed()
            }

        notificationViewWrapperClass
            .hookMethod("getCustomBackgroundColor")
            .intercept { chain ->
                if (!coloredNotificationView) return@intercept chain.proceed()

                val backgroundColor = chain.thisObject.getField("mBackgroundColor") as Int
                if (backgroundColor == 0) return@intercept chain.proceed()

                backgroundColor.withSemiTransparency()
            }

        notificationContentViewClass
            .hookMethod("setSingleLineView")
            .runAfter { chain, _ ->
                if (!coloredNotificationView) return@runAfter

                runCatching {
                    if (chain.thisObject == null) return@runCatching

                    val mEntry = chain.thisObject.getFieldSilently("mNotificationEntry")
                        ?: return@runCatching
                    val singleLineView = chain.thisObject.getFieldSilently("mSingleLineView")
                        ?: return@runCatching

                    val mSbn = mEntry.getField("mSbn")
                    val mN = mSbn.callMethod("getNotification") as Notification

                    if (mN.getExtraFieldSilently("mSecondaryTextColor") != null) {
                        val hybridNotificationView = singleLineView as LinearLayout

                        val mTitleView = hybridNotificationView.getField("mTitleView") as TextView
                        mTitleView.setTextColor(mN.getExtraField("mPrimaryTextColor") as Int)

                        val mTextView = hybridNotificationView.getField("mTextView") as TextView
                        mTextView.setTextColor(mN.getExtraField("mSecondaryTextColor") as Int)
                    }
                }
            }

        fun updateBeforeNotificationContent(args: List<Any?>) {
            if (!coloredNotificationView) return

            runCatching {
                var builder: Notification.Builder? = null
                var mContext: Context? = null

                args.forEach { arg ->
                    when (arg) {
                        is Notification.Builder -> builder = arg
                        is Context -> mContext = arg
                    }
                }

                if (builder == null || mContext == null) return@runCatching

                val notification = builder.getField("mN") as Notification

                notification.initializeColors(builder, mContext)
            }
        }

        fun updateAfterNotificationContent(args: List<Any?>, result: Any?) {
            if (!coloredNotificationView) return

            runCatching {
                var builder: Notification.Builder? = null
                var mContext: Context? = null

                args.forEach { arg ->
                    when (arg) {
                        is Notification.Builder -> builder = arg
                        is Context -> mContext = arg
                    }
                }

                if (builder == null || mContext == null) return@runCatching

                val notification: Notification = builder.notification
                val inflationProgress: Any = result ?: return@runCatching

                notification.setTextColor(inflationProgress, mContext)
            }
        }

        if (notificationContentInflaterClass != null &&
            notificationContentInflaterClass.isMethodAvailable("createRemoteViews")
        ) {
            notificationContentInflaterClass
                .hookMethodMatchPattern(".*createRemoteViews.*")
                .intercept { chain ->
                    updateBeforeNotificationContent(chain.args)
                    chain.proceed().also { updateAfterNotificationContent(chain.args, it) }
                }
        } else {
            val notificationRowContentBinderImplCompanionClass =
                findClass($$"$$SYSTEMUI_PACKAGE.statusbar.notification.row.NotificationRowContentBinderImpl$Companion")

            notificationRowContentBinderImplCompanionClass
                .hookMethodMatchPattern(".*beginInflationAsync.*")
                .intercept { chain ->
                    updateBeforeNotificationContent(chain.args)
                    chain.proceed().also { updateAfterNotificationContent(chain.args, it) }
                }
        }
    }

    private fun hasBlueHue(quantized: Map<Int, Int>): Boolean {
        val hsv = FloatArray(3)
        for (argb in quantized.keys) {
            if (Color.alpha(argb) < 32) continue
            Color.colorToHSV(argb, hsv)
            if (hsv[1] >= 0.15f && hsv[2] >= 0.12f && hsv[0] in 195f..255f) {
                return true
            }
        }
        return false
    }

    private fun Drawable.drawableToBitmap(): Bitmap {
        if (this is ColorDrawable) {
            return createBitmap(1, 1).apply { setPixel(0, 0, color) }
        }
        if (this is BitmapDrawable && bitmap != null && !bitmap.isRecycled) {
            val src = bitmap
            val soft = if (src.config == Bitmap.Config.HARDWARE) {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                src
            }
            if (soft != null) {
                if (soft.width <= MAX_QUANTIZE_SIZE && soft.height <= MAX_QUANTIZE_SIZE) {
                    return soft
                }
                val scale = MAX_QUANTIZE_SIZE.toFloat() / maxOf(soft.width, soft.height)
                val targetW = (soft.width * scale).roundToInt().coerceAtLeast(1)
                val targetH = (soft.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(soft, targetW, targetH, true)
                if (soft !== src && scaled !== soft) soft.recycle()
                return scaled
            }
        }
        val rawW = intrinsicWidth.coerceAtLeast(1)
        val rawH = intrinsicHeight.coerceAtLeast(1)
        val scale = if (rawW > MAX_QUANTIZE_SIZE || rawH > MAX_QUANTIZE_SIZE) {
            MAX_QUANTIZE_SIZE.toFloat() / maxOf(rawW, rawH)
        } else {
            1f
        }
        val targetW = (rawW * scale).roundToInt().coerceAtLeast(1)
        val targetH = (rawH * scale).roundToInt().coerceAtLeast(1)
        val outBitmap = createBitmap(targetW, targetH)
        val canvas = Canvas(outBitmap)
        val savedBounds = Rect(bounds)
        setBounds(0, 0, targetW, targetH)
        draw(canvas)
        bounds = savedBounds
        return outBitmap
    }

    private fun Int.withSemiTransparency(isSemiTransparent: Boolean = true): Int {
        val alphaFactor = if (isSemiTransparent) 0.54f else 1f
        val alpha = (255f * alphaFactor).roundToInt().coerceIn(0, 255)

        return (this and 0x00FFFFFF) or (alpha shl 24)
    }

    private fun Int.hasTransparency(): Boolean {
        val alpha = this ushr 24
        return alpha < 255
    }

    private companion object {
        const val MAX_QUANTIZE_SIZE = 72
        const val MAX_PKG_COLOR_CACHE_SIZE = 128
        const val SCORE_GOOGLE_BLUE = -12417548
        val COLOR_FIELDS = listOf(
            "mBackgroundColor",
            "mProtectionColor",
            "mPrimaryTextColor",
            "mSecondaryTextColor",
            "mPrimaryAccentColor",
            "mSecondaryAccentColor",
            "mTertiaryAccentColor",
            "mOnTertiaryAccentTextColor",
            "mTertiaryFixedDimAccentColor",
            "mOnTertiaryFixedAccentTextColor",
            "mTextColor"
        )
    }
}