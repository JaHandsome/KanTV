package com.kantv.app.ui

import android.view.KeyEvent
import com.kantv.app.catalog.ChannelIdentity

/** 遥控器在两种播放宿主中使用相同的全屏入口。 */
object ChannelBrowseNav {
    enum class Action { PREVIOUS, NEXT, CHANNELS, CONTROLS, MENU }

    fun fullscreenAction(keyCode: Int): Action? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> Action.PREVIOUS
        KeyEvent.KEYCODE_DPAD_DOWN -> Action.NEXT
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Action.CHANNELS
        KeyEvent.KEYCODE_DPAD_RIGHT -> Action.CONTROLS
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> Action.MENU
        else -> null
    }

    fun isConfirmKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    fun cycleGroup(index: Int, offset: Int, count: Int): Int =
        if (count == 0) -1 else (index + offset).mod(count)

    /**
     * 当前频道判定（与原 MainActivity.currentChannel 同一口径）：
     * 先用 activeChannelId 精确命中；失败后用最近播放的频道按
     * [ChannelIdentity.shouldMerge]（身份优先，双方皆无身份时退回行 ID）在频道表中找同一服务。
     *
     * @param playedIdentity 最近播放频道的有效身份（存储的 identityKey，缺失时由调用方
     *   回落到 ChannelIdentity.knownKey(tvgId, name)）。
     */
    fun <T> resolveCurrentChannel(
        channels: List<T>,
        activeChannelId: String?,
        playedId: String?,
        playedIdentity: String?,
        idOf: (T) -> String,
        identityOf: (T) -> String?,
    ): T? {
        if (activeChannelId != null) {
            channels.firstOrNull { idOf(it) == activeChannelId }?.let { return it }
        }
        if (playedId == null) return null
        return channels.firstOrNull { candidate ->
            ChannelIdentity.shouldMerge(playedId, playedIdentity, idOf(candidate), identityOf(candidate))
        }
    }
}
