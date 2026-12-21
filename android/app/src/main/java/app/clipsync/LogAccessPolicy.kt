package app.clipsync

/**
 * Decides what to do about the system-log reader. No Android types, so it is unit-tested on the JVM.
 *
 * Android 13+ rules (LogcatManagerService):
 *  - Each new `logcat` connection needs approval. Only an app that is on top gets the prompt; a request
 *    from the background is declined at once, without telling us.
 *  - The answer (also an automatic "declined") is reused for 60 s for every further request from the app.
 *  - A connection that was approved keeps working until its process ends.
 *
 * Hence: never replace a working reader, never open a connection from the background, and when access is
 * lost while in the background, bring up [LogAccessActivity] so that Android can show its prompt.
 */
object LogAccessPolicy {
    enum class Action { NONE, START, PROMPT }

    /** How long Android reuses an answer, plus a margin. */
    const val DECISION_CACHE_MS = 65_000L

    data class State(
        val sdk: Int,
        val granted: Boolean,      // READ_LOGS
        val alive: Boolean,        // reader process is running
        val approved: Boolean,     // this reader has shown us system log lines
        val ageMs: Long,           // since the reader was started
        val onTop: Boolean,        // our app is the one on screen
        val canPrompt: Boolean,    // screen on, unlocked, allowed to open an activity, and not asked too recently
        val force: Boolean = false,
    )

    fun decide(s: State): Action = when {
        !s.granted -> Action.NONE
        s.alive && s.approved -> Action.NONE
        s.sdk < 33 -> if (!s.alive || s.force) Action.START else Action.NONE
        s.onTop -> if (!s.alive || s.force || s.ageMs > DECISION_CACHE_MS) Action.START else Action.NONE
        // Give a fresh reader a moment: its first system lines arrive as soon as another app opens.
        s.alive && s.ageMs < 20_000 -> Action.NONE
        s.canPrompt -> Action.PROMPT
        else -> Action.NONE
    }
}

/** Recognises the lines the log reader is interested in (`logcat -v brief`). */
object LogLines {
    /** Any line from the system tags we asked for proves that access was approved. */
    fun provesAccess(line: String): Boolean = TAGS.any { t -> line.length > 2 && line[1] == '/' && line.startsWith(t, 2) }

    fun isDenial(line: String, pkg: String): Boolean {
        val i = line.indexOf(DENY)
        if (i < 0 || !line.startsWith(pkg, i + DENY.length)) return false
        val next = line.getOrNull(i + DENY.length + pkg.length)
        return next == null || !(next.isLetterOrDigit() || next == '.' || next == '_')
    }

    private const val DENY = "Denying clipboard access to "
    private val TAGS = listOf("ClipboardService", "ActivityTaskManager", "LogcatManagerService")
}
