package app.clipsync

/**
 * Recognises, from accessibility events, that something was probably copied. No Android types, so it is unit-tested.
 * A wrong guess is harmless: the watcher then looks at the clipboard's timestamp and finds nothing new.
 */
object CopySignals {
    enum class Event { MESSAGE, CLICK, OTHER }

    /** MESSAGE: the system or an app says that it has copied. CLICK: "Copy" was tapped, so the clip may still be on its way. */
    enum class Signal { MESSAGE, CLICK }

    const val SYSTEM_UI = "com.android.systemui"

    /**
     * [isNotification]: a real notification, not a toast. [copyLabels]: Android's own words for Copy and Cut in the
     * phone's language. [ownName]: this app's name, to ignore "ClipSync pasted from your clipboard".
     */
    fun detect(event: Event, pkg: String, isNotification: Boolean, texts: List<String>, copyLabels: List<String>, ownName: String): Signal? {
        if (event == Event.CLICK) {
            return if (texts.any { t -> t.length <= 40 && (copyLabels + "Copy").any { startsWithWord(t.trim(), it) } }) Signal.CLICK else null
        }
        if (isNotification || texts.any { it.contains(ownName) }) return null
        // Samsung's System UI shows "Copied to clipboard" for every copy in any app. Toasts of other apps carry that
        // app's package, so a toast from System UI itself needs no text match and this works in any language.
        if (event == Event.MESSAGE && pkg == SYSTEM_UI) return Signal.MESSAGE
        return if (texts.any { t -> t.length <= 120 && COPIED.any { t.contains(it, ignoreCase = true) } }) Signal.MESSAGE else null
    }

    private fun startsWithWord(t: String, label: String) =
        label.isNotEmpty() && t.startsWith(label, ignoreCase = true) && t.getOrNull(label.length)?.isLetter() != true

    private val COPIED = listOf(
        "copied", "clipboard", "kopiert", "copié", "copiad", "copiat", "gekopieerd", "skopiowano", "kopyaland",
        "скопирован", "复制", "複製", "コピー", "복사",
    )
}
