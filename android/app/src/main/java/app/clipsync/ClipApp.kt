package app.clipsync

import android.app.Application
import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Remembers the last crash of either process, so that it can be seen on the Setup screen without a computer. */
class ClipApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val at = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US).format(Date())
                // Class names and line numbers only: an exception message could contain clip text.
                val where = generateSequence(e) { it.cause }.take(3).joinToString("\n") { x ->
                    x.javaClass.simpleName + x.stackTrace.take(6).joinToString("") { "\n  ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                }
                file(this).writeText("${version(this)}\n$at in ${if (getProcessNameCompat().endsWith(":watch")) "watcher" else "app"}\n$where")
            } catch (_: Throwable) { /* nothing more to be done */ }
            next?.uncaughtException(t, e)
        }
    }

    private fun getProcessNameCompat(): String =
        if (android.os.Build.VERSION.SDK_INT >= 28) getProcessName() else File("/proc/self/cmdline").readText().trim('\u0000')

    companion object {
        private fun file(ctx: Context) = File(ctx.filesDir, "crash.txt")
        private fun version(ctx: Context) = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()

        /** The last crash of this version of the app, or an empty string. */
        fun lastCrash(ctx: Context): String = try {
            val s = file(ctx).takeIf { it.exists() }?.readText().orEmpty()
            if (s.substringBefore('\n') == version(ctx)) s.substringAfter('\n', "") else ""
        } catch (_: Exception) { "" }
    }
}
