package com.andrerinas.openheadunit.bike.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.andrerinas.openheadunit.R
import java.util.WeakHashMap

/**
 * Runtime Light/Dark theme switcher for BikePilot Headunit that works WITHOUT calling `recreate()`
 * (preserving live Android Auto projection and Bluetooth OBD-II connections).
 *
 * Dark Mode always restores every view's exact original XML drawable, color, tint, and shadow so
 * the existing monochrome stealth Dark Mode stays 100% unchanged.
 */
class BikeThemeHelper(private val context: Context) {

    private val density = context.resources.displayMetrics.density

    private enum class BgToken {
        BG, BG_ELEVATED, NAV_BG, TOPBAR_BG, CARD_ALT, DIVIDER,
        CARD, CARD_GEAR, BTN_PRIMARY, BTN_PRIMARY_CIRCLE,
        BTN_SECONDARY, BTN_ICON_CIRCLE, BTN_DANGER,
        INPUT, PILL, CHIP, AA_CONTAINER, AA_BORDER,
        TAB_ACTIVE, TAB_INACTIVE, TAB_INDICATOR
    }

    private class DarkSnapshot(
        val background: Drawable?,
        val bgToken: BgToken?,
        val textColors: ColorStateList?,
        val hintColors: ColorStateList?,
        val tintList: ColorStateList?,
        val shadowRadius: Float,
        val shadowDx: Float,
        val shadowDy: Float,
        val shadowColor: Int,
        val thumbTint: ColorStateList?,
        val trackTint: ColorStateList?,
        val seekProgressTint: ColorStateList?,
        val seekThumbTint: ColorStateList?
    )

    private val snapshots = WeakHashMap<View, DarkSnapshot>()
    private val drawableStateMap = LinkedHashMap<Drawable.ConstantState, BgToken>()

    init {
        registerState(R.drawable.bike_card_bg, BgToken.CARD)
        registerState(R.drawable.bike_card_gear_bg, BgToken.CARD_GEAR)
        registerState(R.drawable.bike_btn_primary, BgToken.BTN_PRIMARY)
        registerState(R.drawable.bike_btn_primary_circle, BgToken.BTN_PRIMARY_CIRCLE)
        registerState(R.drawable.bike_btn_secondary, BgToken.BTN_SECONDARY)
        registerState(R.drawable.bike_btn_icon_circle, BgToken.BTN_ICON_CIRCLE)
        registerState(R.drawable.bike_btn_danger, BgToken.BTN_DANGER)
        registerState(R.drawable.bike_input_bg, BgToken.INPUT)
        registerState(R.drawable.bike_pill_bg, BgToken.PILL)
        registerState(R.drawable.bike_chip_bg, BgToken.CHIP)
        registerState(R.drawable.bike_aa_container_bg, BgToken.AA_CONTAINER)
        registerState(R.drawable.bike_aa_border_overlay, BgToken.AA_BORDER)
        registerState(R.drawable.bike_tab_active_bg, BgToken.TAB_ACTIVE)
        registerState(R.drawable.bike_tab_inactive_bg, BgToken.TAB_INACTIVE)
        registerState(R.drawable.bike_tab_indicator_bar, BgToken.TAB_INDICATOR)
    }

    private fun registerState(resId: Int, token: BgToken) {
        val state = ContextCompat.getDrawable(context, resId)?.constantState ?: return
        drawableStateMap[state] = token
    }

    /** Recursively applies Light or Dark styling, skipping views in [skipIds] (e.g. live AA map). */
    fun applyTree(root: View, light: Boolean, skipIds: Set<Int> = emptySet()) {
        if (root.id != View.NO_ID && skipIds.contains(root.id)) return
        applySingle(root, light)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyTree(root.getChildAt(i), light, skipIds)
            }
        }
    }

    fun textPrimary(light: Boolean): Int =
        if (light) COLOR_LIGHT_TEXT_PRIMARY else ContextCompat.getColor(context, R.color.bike_text_primary)

    fun textSecondary(light: Boolean): Int =
        if (light) COLOR_LIGHT_TEXT_SECONDARY else ContextCompat.getColor(context, R.color.bike_text_secondary)

    fun textMuted(light: Boolean): Int =
        if (light) COLOR_LIGHT_TEXT_MUTED else ContextCompat.getColor(context, R.color.bike_text_muted)

    fun accentPrimary(light: Boolean): Int =
        if (light) COLOR_LIGHT_TEXT_PRIMARY else ContextCompat.getColor(context, R.color.bike_accent_cyan)

    fun green(light: Boolean): Int =
        if (light) COLOR_LIGHT_GREEN else ContextCompat.getColor(context, R.color.bike_connected_green)

    fun amber(light: Boolean): Int =
        if (light) COLOR_LIGHT_AMBER else ContextCompat.getColor(context, R.color.bike_amber)

    fun red(light: Boolean): Int =
        if (light) COLOR_LIGHT_RED else ContextCompat.getColor(context, R.color.bike_redline)

    fun dropdownBg(light: Boolean): Int =
        if (light) COLOR_LIGHT_SURFACE else ContextCompat.getColor(context, R.color.bike_card_alt)

    private var lightTabActiveCache: Drawable? = null
    private var lightTabInactiveCache: Drawable? = null
    private var darkTabActiveCache: Drawable? = null
    private var darkTabInactiveCache: Drawable? = null

    fun tabActiveBg(light: Boolean): Drawable {
        return if (light) {
            lightTabActiveCache ?: makeLightDrawable(BgToken.TAB_ACTIVE).also { lightTabActiveCache = it }
        } else {
            darkTabActiveCache ?: ContextCompat.getDrawable(context, R.drawable.bike_tab_active_bg)!!.also { darkTabActiveCache = it }
        }
    }

    fun tabInactiveBg(light: Boolean): Drawable {
        return if (light) {
            lightTabInactiveCache ?: makeLightDrawable(BgToken.TAB_INACTIVE).also { lightTabInactiveCache = it }
        } else {
            darkTabInactiveCache ?: ContextCompat.getDrawable(context, R.drawable.bike_tab_inactive_bg)!!.also { darkTabInactiveCache = it }
        }
    }

    fun btnPrimaryBg(light: Boolean): Drawable =
        if (light) makeLightDrawable(BgToken.BTN_PRIMARY)
        else ContextCompat.getDrawable(context, R.drawable.bike_btn_primary)!!

    fun btnSecondaryBg(light: Boolean): Drawable =
        if (light) makeLightDrawable(BgToken.BTN_SECONDARY)
        else ContextCompat.getDrawable(context, R.drawable.bike_btn_secondary)!!

    fun btnPrimaryText(light: Boolean): Int =
        if (light) Color.WHITE else Color.BLACK

    fun dialogStyle(light: Boolean): Int =
        if (light) androidx.appcompat.R.style.Theme_AppCompat_Light_Dialog_Alert
        else R.style.DarkAlertDialog

    private fun applySingle(view: View, light: Boolean) {
        val snap = snapshots[view] ?: captureSnapshot(view).also { snapshots[view] = it }

        // Background
        val token = snap.bgToken
        if (token != null) {
            if (light) {
                view.background = makeLightDrawable(token)
            } else {
                view.background = snap.background
            }
        }

        // Text / EditText
        if (view is TextView) {
            val origText = snap.textColors
            if (origText != null) {
                if (light) {
                    val mapped = mapTextColor(origText.defaultColor)
                    if (mapped != null) view.setTextColor(mapped)
                } else {
                    view.setTextColor(origText)
                }
            }
            val origHint = snap.hintColors
            if (origHint != null) {
                if (light) {
                    view.setHintTextColor(COLOR_LIGHT_TEXT_SUBTLE)
                } else {
                    view.setHintTextColor(origHint)
                }
            }
            if (snap.shadowRadius > 0f) {
                if (light) {
                    view.setShadowLayer(0f, 0f, 0f, 0)
                } else {
                    view.setShadowLayer(snap.shadowRadius, snap.shadowDx, snap.shadowDy, snap.shadowColor)
                }
            }
        }

        // ImageView tint
        if (view is ImageView) {
            val origTint = snap.tintList
            if (origTint != null) {
                if (light) {
                    val mapped = mapTintColor(origTint.defaultColor)
                    if (mapped != null) {
                        ImageViewCompat.setImageTintList(view, ColorStateList.valueOf(mapped))
                    }
                } else {
                    ImageViewCompat.setImageTintList(view, origTint)
                }
            }
        }

        // SwitchCompat (minimal sleek pill toggle)
        if (view is SwitchCompat) {
            if (light) {
                val thumbStates = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(Color.WHITE, Color.WHITE)
                )
                val trackStates = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(COLOR_LIGHT_TEXT_PRIMARY, Color.parseColor("#D4D4D8"))
                )
                view.thumbTintList = thumbStates
                view.trackTintList = trackStates
            } else {
                view.thumbTintList = snap.thumbTint
                view.trackTintList = snap.trackTint
            }
        }

        // SeekBar
        if (view is SeekBar && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            if (light) {
                view.progressTintList = ColorStateList.valueOf(COLOR_LIGHT_TEXT_PRIMARY)
                view.thumbTintList = ColorStateList.valueOf(COLOR_LIGHT_TEXT_PRIMARY)
                view.progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#D4D4D8"))
            } else {
                view.progressTintList = snap.seekProgressTint
                view.thumbTintList = snap.seekThumbTint
                view.progressBackgroundTintList = null
            }
        }
    }

    private fun captureSnapshot(view: View): DarkSnapshot {
        val bg = view.background
        val bgToken = matchBgToken(view, bg)
        val tv = view as? TextView
        val iv = view as? ImageView
        val sw = view as? SwitchCompat
        val sb = view as? SeekBar
        val shadowRadius = if (tv != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) tv.shadowRadius else 0f
        val shadowDx = if (tv != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) tv.shadowDx else 0f
        val shadowDy = if (tv != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) tv.shadowDy else 0f
        val shadowColor = if (tv != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) tv.shadowColor else 0
        val seekProgTint = if (sb != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) sb.progressTintList else null
        val seekThumbTint = if (sb != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) sb.thumbTintList else null
        return DarkSnapshot(
            background = bg,
            bgToken = bgToken,
            textColors = tv?.textColors,
            hintColors = tv?.hintTextColors,
            tintList = iv?.let { ImageViewCompat.getImageTintList(it) },
            shadowRadius = shadowRadius,
            shadowDx = shadowDx,
            shadowDy = shadowDy,
            shadowColor = shadowColor,
            thumbTint = sw?.thumbTintList,
            trackTint = sw?.trackTintList,
            seekProgressTint = seekProgTint,
            seekThumbTint = seekThumbTint
        )
    }

    private fun matchBgToken(view: View, bg: Drawable?): BgToken? {
        val tag = view.tag as? String
        if (tag != null) {
            when (tag) {
                "bg_btn_primary" -> return BgToken.BTN_PRIMARY
                "bg_btn_primary_circle" -> return BgToken.BTN_PRIMARY_CIRCLE
                "bg_btn_secondary" -> return BgToken.BTN_SECONDARY
                "bg_btn_icon_circle" -> return BgToken.BTN_ICON_CIRCLE
                "bg_btn_danger" -> return BgToken.BTN_DANGER
                "bg_card_gear" -> return BgToken.CARD_GEAR
                "bg_chip" -> return BgToken.CHIP
                "bg_tab_active" -> return BgToken.TAB_ACTIVE
                "bg_tab_inactive" -> return BgToken.TAB_INACTIVE
                "bg_tab_indicator" -> return BgToken.TAB_INDICATOR
            }
        }
        if (bg == null) return null
        if (bg is ColorDrawable) {
            return when (bg.color) {
                0xFF000000.toInt() -> BgToken.BG
                0xFF08080A.toInt() -> BgToken.BG_ELEVATED
                0xFF050506.toInt() -> BgToken.NAV_BG
                0xFF040405.toInt() -> BgToken.TOPBAR_BG
                0xFF131316.toInt() -> BgToken.CARD_ALT
                0xFF1A1A1E.toInt() -> BgToken.DIVIDER
                else -> null
            }
        }
        val state = bg.constantState ?: return null
        return drawableStateMap[state]
    }

    private fun mapTextColor(c: Int): Int? = when (c) {
        0xFFFFFFFF.toInt(), 0xFFF1F5F9.toInt(), 0xFFF4F4F5.toInt(), 0xFFE5E7EB.toInt() -> COLOR_LIGHT_TEXT_PRIMARY
        0xFFD4D4D8.toInt(), 0xFFD1D5DB.toInt() -> COLOR_LIGHT_TEXT_SECONDARY
        0xFF8A8A93.toInt(), 0xFF7C8692.toInt(), 0xFF6E7781.toInt() -> COLOR_LIGHT_TEXT_MUTED
        0xFF5A5A62.toInt() -> COLOR_LIGHT_TEXT_SUBTLE
        0xFF000000.toInt() -> Color.WHITE // primary button text flips onto obsidian button
        0xFF22C55E.toInt(), 0xFF10B981.toInt() -> COLOR_LIGHT_GREEN
        0xFFF59E0B.toInt() -> COLOR_LIGHT_AMBER
        0xFFEF4444.toInt(), 0xFFE53935.toInt() -> COLOR_LIGHT_RED
        else -> null
    }

    private fun mapTintColor(c: Int): Int? = when (c) {
        0xFFFFFFFF.toInt(), 0xFFF1F5F9.toInt(), 0xFFF4F4F5.toInt(), 0xFFE5E7EB.toInt() -> COLOR_LIGHT_TEXT_PRIMARY
        0xFFD4D4D8.toInt(), 0xFFD1D5DB.toInt() -> COLOR_LIGHT_TEXT_SECONDARY
        0xFF8A8A93.toInt(), 0xFF7C8692.toInt(), 0xFF6E7781.toInt() -> COLOR_LIGHT_TEXT_MUTED
        0xFF000000.toInt() -> Color.WHITE
        0xFF22C55E.toInt(), 0xFF10B981.toInt() -> COLOR_LIGHT_GREEN
        0xFFF59E0B.toInt() -> COLOR_LIGHT_AMBER
        0xFFEF4444.toInt(), 0xFFE53935.toInt() -> COLOR_LIGHT_RED
        else -> null
    }

    private fun dp(v: Float): Float = v * density
    private fun strokePx(v: Float = 1f): Int = (v * density).toInt().coerceAtLeast(1)

    private fun rect(fill: Int, radiusDp: Float, stroke: Int = 0, strokeWidthDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp)
            if (stroke != 0) setStroke(strokePx(strokeWidthDp), stroke)
        }

    private fun oval(fill: Int, stroke: Int = 0, strokeWidthDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (stroke != 0) setStroke(strokePx(strokeWidthDp), stroke)
        }

    private fun makeLightDrawable(token: BgToken): Drawable = when (token) {
        BgToken.BG -> ColorDrawable(COLOR_LIGHT_BG)
        BgToken.BG_ELEVATED -> ColorDrawable(Color.parseColor("#EAEAEF"))
        BgToken.NAV_BG -> ColorDrawable(COLOR_LIGHT_SURFACE)
        BgToken.TOPBAR_BG -> ColorDrawable(COLOR_LIGHT_SURFACE)
        BgToken.CARD_ALT -> ColorDrawable(Color.parseColor("#E4E4E7"))
        BgToken.DIVIDER -> ColorDrawable(COLOR_LIGHT_BORDER)
        BgToken.CARD -> rect(COLOR_LIGHT_SURFACE, 10f, COLOR_LIGHT_BORDER)
        BgToken.CARD_GEAR -> rect(COLOR_LIGHT_SURFACE, 11f, COLOR_LIGHT_BORDER_STRONG)
        BgToken.BTN_PRIMARY -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rect(Color.parseColor("#3F3F46"), 8f))
            addState(intArrayOf(-android.R.attr.state_enabled), rect(Color.parseColor("#D4D4D8"), 8f))
            addState(intArrayOf(), rect(COLOR_LIGHT_TEXT_PRIMARY, 8f))
        }
        BgToken.BTN_PRIMARY_CIRCLE -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), oval(Color.parseColor("#3F3F46")))
            addState(intArrayOf(), oval(COLOR_LIGHT_TEXT_PRIMARY))
        }
        BgToken.BTN_SECONDARY -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rect(Color.parseColor("#E4E4E7"), 8f, COLOR_LIGHT_TEXT_PRIMARY))
            addState(intArrayOf(), rect(COLOR_LIGHT_BG, 8f, COLOR_LIGHT_BORDER_STRONG))
        }
        BgToken.BTN_ICON_CIRCLE -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), oval(Color.parseColor("#E4E4E7"), COLOR_LIGHT_TEXT_PRIMARY))
            addState(intArrayOf(), oval(COLOR_LIGHT_SURFACE, COLOR_LIGHT_BORDER_STRONG))
        }
        BgToken.BTN_DANGER -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rect(Color.parseColor("#FECACA"), 8f, COLOR_LIGHT_RED))
            addState(intArrayOf(), rect(Color.parseColor("#FEE2E2"), 8f, COLOR_LIGHT_RED))
        }
        BgToken.INPUT -> rect(COLOR_LIGHT_SURFACE, 6f, Color.parseColor("#A1A1AA"))
        BgToken.PILL -> rect(COLOR_LIGHT_SURFACE, 12f, COLOR_LIGHT_BORDER)
        BgToken.CHIP -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rect(Color.parseColor("#E4E4E7"), 14f, COLOR_LIGHT_TEXT_PRIMARY))
            addState(intArrayOf(), rect(COLOR_LIGHT_BG, 14f, COLOR_LIGHT_BORDER))
        }
        BgToken.AA_CONTAINER -> rect(COLOR_LIGHT_SURFACE, 10f, COLOR_LIGHT_BORDER)
        BgToken.AA_BORDER -> rect(Color.TRANSPARENT, 10f, COLOR_LIGHT_BORDER_STRONG)
        BgToken.TAB_ACTIVE -> GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x1F000000, 0x08000000, 0x00000000)
        )
        BgToken.TAB_INACTIVE -> StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(0x12000000))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        BgToken.TAB_INDICATOR -> ColorDrawable(COLOR_LIGHT_TEXT_PRIMARY)
    }

    companion object {
        val COLOR_LIGHT_BG = Color.parseColor("#F4F4F6")
        val COLOR_LIGHT_SURFACE = Color.parseColor("#FFFFFF")
        val COLOR_LIGHT_BORDER = Color.parseColor("#D4D4D8")
        val COLOR_LIGHT_BORDER_STRONG = Color.parseColor("#B4B4BE")
        val COLOR_LIGHT_TEXT_PRIMARY = Color.parseColor("#0A0A0C")
        val COLOR_LIGHT_TEXT_SECONDARY = Color.parseColor("#27272A")
        val COLOR_LIGHT_TEXT_MUTED = Color.parseColor("#52525B")
        val COLOR_LIGHT_TEXT_SUBTLE = Color.parseColor("#71717A")
        val COLOR_LIGHT_GREEN = Color.parseColor("#15803D")
        val COLOR_LIGHT_AMBER = Color.parseColor("#B45309")
        val COLOR_LIGHT_RED = Color.parseColor("#DC2626")
    }
}
