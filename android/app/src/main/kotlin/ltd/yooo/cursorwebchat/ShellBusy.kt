package ltd.yooo.cursorwebchat

/**
 * 决策·busy-gate: 改当前 origin 只认朗读未结束,不认 Run watch,不读网页 DOM。
 * 对话进行中允许切站;切站前先拆监听(决策·drop-watch-on-switch)。
 */
object ShellBusy {
    @Volatile
    private var ttsPlaying: Boolean = false

    fun setTtsPlaying(playing: Boolean) {
        ttsPlaying = playing
    }

    fun isBusy(): Boolean = ttsPlaying
}
