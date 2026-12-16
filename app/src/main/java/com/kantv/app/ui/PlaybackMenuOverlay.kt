package com.kantv.app.ui

import android.app.Activity
import android.view.Gravity
import android.view.KeyEvent
import android.widget.Button
import android.widget.FrameLayout

internal enum class MenuItem(val label: String) {
    CHANNELS("切换频道"), MANAGE("管理"), EXIT("退出看电视"), CONFIRM("确认退出"), CANCEL("取消"),
}

/** 退出只能从确认页触发，默认焦点落在取消，避免连按确认误退。 */
internal class PlaybackMenuState(
    private val manage: () -> Unit,
    private val exit: () -> Unit,
    private val dismiss: () -> Unit,
    private val switchChannel: (() -> Unit)? = null,
) {
    var confirming = false
        private set

    val items: List<MenuItem>
        get() = when {
            confirming -> listOf(MenuItem.CONFIRM, MenuItem.CANCEL)
            switchChannel != null -> listOf(MenuItem.CHANNELS, MenuItem.MANAGE, MenuItem.EXIT)
            else -> listOf(MenuItem.MANAGE, MenuItem.EXIT)
        }

    fun select(item: MenuItem) {
        if (item !in items) return
        when (item) {
            MenuItem.CHANNELS -> switchChannel?.invoke()
            MenuItem.MANAGE -> manage()
            MenuItem.EXIT -> confirming = true
            MenuItem.CONFIRM -> exit()
            MenuItem.CANCEL -> dismiss()
        }
    }
}

internal class PlaybackMenuOverlay(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    manage: () -> Unit,
    exit: () -> Unit,
    dismiss: () -> Unit,
    switchChannel: (() -> Unit)? = null,
) {
    private val state = PlaybackMenuState(manage, exit, dismiss, switchChannel)
    private val card = ui.cardPanel(paddingHDp = 18, paddingVDp = 18, radiusDp = 20)
    private var buttons = emptyList<Button>()

    fun show() {
        root.addView(card, ui.floatingLayout(280, Gravity.CENTER))
        render()
    }

    private fun render() {
        card.removeAllViews()
        buttons = state.items.map { item ->
            ui.pillRow(
                label = item.label,
                heightDp = 52,
                radiusDp = 10,
                paddingHDp = 14,
                marginVDp = 6,
                textSp = 18f,
                idleColor = ui.item,
                idleTextColor = if (item == MenuItem.CONFIRM) ui.exitAccent else ui.textColor,
            ) {
                state.select(item)
                if (item == MenuItem.EXIT) render()
            }.apply { gravity = Gravity.CENTER }.also { card.addView(it) }
        }
        buttons[if (state.confirming) buttons.lastIndex else 0].requestFocus()
    }

    fun handleKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (buttons.isEmpty()) return true
                val offset = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                val index = buttons.indexOf(activity.currentFocus)
                val target = if (index < 0) 0 else (index + offset).coerceIn(buttons.indices)
                buttons[target].requestFocus()
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_TAB -> Unit
            else -> return false
        }
        return true
    }
}
