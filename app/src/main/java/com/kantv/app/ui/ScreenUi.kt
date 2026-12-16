package com.kantv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setPadding
import com.kantv.app.R

/** 两个播放宿主共用的浮层、字号与遥控焦点样式。 */
class ScreenUi(private val context: Context) {
    val ink = context.getColor(R.color.tv_black)
    val textColor = context.getColor(R.color.tv_text)
    val muted = context.getColor(R.color.tv_muted)
    val accent = context.getColor(R.color.tv_accent)
    val item = context.getColor(R.color.tv_item)
    val border = context.getColor(R.color.tv_border)
    val exitAccent = context.getColor(R.color.tv_exit_accent)
    val tabActive = context.getColor(R.color.tv_tab_active)
    val tabIdle = context.getColor(R.color.tv_tab_idle)
    private val live = context.getColor(R.color.tv_live)
    private val focusLive = context.getColor(R.color.tv_focus_live)
    private val focusStar = context.getColor(R.color.tv_focus_star)
    private val capsuleColor = context.getColor(R.color.tv_capsule)
    private val metrics = context.resources.displayMetrics

    fun dp(value: Int) = (value * metrics.density).toInt()

    fun rounded(color: Int, radiusDp: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    fun surface(radiusDp: Int = 20) = rounded(context.getColor(R.color.tv_surface), radiusDp).apply {
        setStroke(dp(1).coerceAtLeast(1), border)
    }

    /** 真胶囊：微浮条与状态提示共用，半径拉满保证任何高度都是圆头。 */
    fun capsule() = rounded(capsuleColor, 999).apply {
        setStroke(dp(1).coerceAtLeast(1), border)
    }

    fun pagePanel(padding: Int = 22) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padding))
        background = surface()
    }

    /** 横向/纵向内边距可分开的浮层卡片。 */
    fun cardPanel(paddingHDp: Int = 18, paddingVDp: Int = 18, radiusDp: Int = 20) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(paddingHDp), dp(paddingVDp), dp(paddingHDp), dp(paddingVDp))
        background = surface(radiusDp)
    }

    fun floatingLayout(widthDp: Int, gravity: Int) = FrameLayout.LayoutParams(
        minOf(dp(widthDp), metrics.widthPixels - dp(56)), WRAP_CONTENT, gravity,
    ).apply { setMargins(dp(28), dp(28), dp(28), dp(28)) }

    fun title(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(textColor)
        textSize = 23f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 0, 0, dp(12))
    }

    /** 页面标题 + 1dp 发丝分隔线。 */
    fun pageTitle(text: String) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(title(text).apply { setPadding(0, 0, 0, dp(10)) })
        addView(divider())
    }

    fun divider(topDp: Int = 0, bottomDp: Int = 12) = View(context).apply {
        setBackgroundColor(border)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
            setMargins(0, dp(topDp), 0, dp(bottomDp))
        }
    }

    fun body(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(muted)
        textSize = 16f
        setPadding(0, dp(6), 0, dp(10))
    }

    /** 输入框底：聚焦时描边换成暖象牙，未聚焦保持发丝灰。 */
    fun fieldBackground(focused: Boolean) = rounded(item, 12).apply {
        setStroke(dp(1).coerceAtLeast(1), if (focused) textColor else border)
    }

    /**
     * 遥控焦点药丸行：聚焦整条翻成暖象牙底 + 墨色字，未聚焦保持安静底色。
     * [onFocusChanged] 在颜色切换之后回调，用于按焦点重排彩色标记（●/★/✓）。
     */
    fun pillRow(
        label: CharSequence,
        heightDp: Int = 44,
        radiusDp: Int = 10,
        paddingHDp: Int = 14,
        marginVDp: Int = 3,
        textSp: Float = 17f,
        idleColor: Int = Color.TRANSPARENT,
        idleTextColor: Int = textColor,
        onRowFocused: ((tag: Any?) -> Unit)? = null,
        onFocusChanged: ((Button, Boolean) -> Unit)? = null,
        action: () -> Unit,
    ) = Button(context).apply {
        text = label
        textSize = textSp
        isAllCaps = false
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(idleTextColor)
        isFocusable = true
        stateListAnimator = null
        minWidth = 0
        minimumWidth = 0
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(textColor, radiusDp))
            addState(intArrayOf(), rounded(idleColor, radiusDp))
        }
        setPadding(dp(paddingHDp), 0, dp(paddingHDp), 0)
        setOnClickListener { action() }
        setOnFocusChangeListener { view, focused ->
            setTextColor(if (focused) ink else idleTextColor)
            setTypeface(Typeface.DEFAULT, if (focused) Typeface.BOLD else Typeface.NORMAL)
            onFocusChanged?.invoke(this, focused)
            if (focused) onRowFocused?.invoke(view.tag)
        }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(heightDp)).apply {
            setMargins(0, dp(marginVDp), 0, dp(marginVDp))
        }
    }

    fun tvButton(
        label: CharSequence,
        onRowFocused: ((tag: Any?) -> Unit)? = null,
        action: () -> Unit,
    ) = pillRow(
        label = label,
        heightDp = 48,
        radiusDp = 12,
        paddingHDp = 12,
        marginVDp = 3,
        textSp = 18f,
        idleColor = item,
        onRowFocused = onRowFocused,
        action = action,
    )

    fun channelPanelWidth() = channelPanelWidth(metrics.widthPixels, metrics.density)

    fun channelOsdCard(root: FrameLayout) = TextView(context).apply {
        setTextColor(textColor)
        textSize = 20f
        setTypeface(typeface, Typeface.BOLD)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(22), dp(10), dp(22), dp(10))
        maxWidth = (metrics.widthPixels * 0.42f).toInt()
        background = capsule()
        visibility = View.GONE
        root.addView(this, floatingLayout(420, Gravity.BOTTOM or Gravity.START).apply { width = WRAP_CONTENT })
    }

    /**
     * 频道名 + 前缀标记。聚焦时把 ● / ★ 换成深色高对比版本，
     * 否则朱红与漆金压在暖象牙底上只有 2:1，3 米外看不清。
     */
    fun channelLabel(name: String, active: Boolean, favorite: Boolean, focused: Boolean = false): CharSequence {
        val label = channelRowText(name, active, favorite)
        if (!active && !favorite) return label
        return SpannableString(label).apply {
            if (active) {
                setSpan(ForegroundColorSpan(if (focused) focusLive else live), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (favorite) {
                val star = if (active) 2 else 0
                setSpan(
                    ForegroundColorSpan(if (focused) focusStar else accent),
                    star,
                    star + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }

    /** 选中项的 ✓：未聚焦漆金，聚焦墨色。 */
    fun choiceLabel(label: String, focused: Boolean): CharSequence {
        val mark = label.indexOf('✓')
        if (mark < 0) return label
        return SpannableString(label).apply {
            setSpan(
                ForegroundColorSpan(if (focused) ink else accent),
                mark,
                mark + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }
}

/**
 * 左侧频道条宽度：1080p（1920px @2x）落在约 260dp，中文台名不再被挤成省略号；
 * 4K 封顶 300dp，窄屏永远给右侧画面留出至少 56dp。
 */
internal fun channelPanelWidth(available: Int, density: Float): Int {
    if (available <= 0) return 0
    val ceiling = (available - (56 * density).toInt()).coerceAtLeast(0)
    return (available * 0.27f).toInt()
        .coerceIn((240 * density).toInt(), (300 * density).toInt())
        .coerceAtMost(ceiling)
}
