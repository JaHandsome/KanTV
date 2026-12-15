package com.kantv.app.playback

/** 契约 §6。Activity 交接时两个宿主可能短暂重叠，各自只撤销自己的占用。 */
object PlaybackActivityFlag {
    private val owners = mutableSetOf<String>()

    @Synchronized
    fun acquire(owner: String) {
        owners.add(owner)
    }

    @Synchronized
    fun release(owner: String) {
        owners.remove(owner)
    }

    @Synchronized
    fun isActive(): Boolean = owners.isNotEmpty()

    @Synchronized
    internal fun clearForTest() = owners.clear()
}
