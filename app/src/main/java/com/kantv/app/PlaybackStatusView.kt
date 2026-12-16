package com.kantv.app

import android.content.Context
import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.kantv.app.ui.ScreenUi

/** 仅负责状态展示，加载和恢复时机由播放宿主决定。 */
internal class PlaybackStatusView(context: Context) {
    private val ui = ScreenUi(context)
    private val root = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(ui.dp(22), ui.dp(10), ui.dp(22), ui.dp(10))
        background = ui.capsule()
    }
    private val spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
        indeterminateTintList = ColorStateList.valueOf(ui.accent)
    }
    private val title = TextView(context).apply {
        setTextColor(ui.textColor)
        textSize = 16f
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val hideRunnable = Runnable { hide() }

    init {
        root.addView(spinner, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply {
            marginEnd = ui.dp(10)
        })
        root.addView(title)
    }

    fun attachTo(container: FrameLayout) {
        if (root.parent === container) return
        (root.parent as? FrameLayout)?.removeView(root)
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        container.addView(root, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(ui.dp(28), 0, ui.dp(28), ui.dp(28))
        })
    }

    /** 正在加载/正在自动重试。 */
    fun showLoading(headline: String, detail: String) {
        root.removeCallbacks(hideRunnable)
        spinner.visibility = View.VISIBLE
        title.text = compactStatusText(headline, detail)
        root.visibility = View.VISIBLE
        root.bringToFront()
    }

    /** 恢复成功：只给一次确认，1.5 秒后自动消失。 */
    fun showRecovered(headline: String = "已自动恢复", detail: String = "继续播放") {
        root.removeCallbacks(hideRunnable)
        spinner.visibility = View.GONE
        title.text = compactStatusText(headline, detail)
        root.visibility = View.VISIBLE
        root.bringToFront()
        root.postDelayed(hideRunnable, RECOVERED_HIDE_DELAY_MS)
    }

    /** 画面就绪 / 用户离开：立即隐藏，不打扰观看。 */
    fun hide() {
        root.removeCallbacks(hideRunnable)
        root.visibility = View.GONE
    }

    private companion object {
        const val RECOVERED_HIDE_DELAY_MS = 1_500L
    }
}

internal fun compactStatusText(headline: String, detail: String): String {
    val title = headline.removePrefix("这个频道还没起来，")
    val hint = detail.substringBefore(" · ").removeSuffix("，请稍候")
    return when (hint) {
        "", "正在加载", "请稍候", "继续播放" -> title
        else -> "$title · $hint"
    }
}
