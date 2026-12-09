package org.lumennvr.app.media

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Logcat plus a small file in app storage (`files/lumen-debug.log`), so playback problems
 * can be read after the phone's log buffer has rolled over. Never pass credentials here.
 */
object DebugLog {
    private const val MAX_BYTES = 512 * 1024
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    @Volatile private var file: File? = null

    fun init(context: Context) {
        if (file == null) file = File(context.filesDir, "lumen-debug.log")
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        runCatching { if (error != null) Log.e(tag, message, error) else Log.e(tag, message) }
        val target = file ?: return
        val cause = error?.let { e ->
            " | " + generateSequence(e) { it.cause }.take(4).joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
        }.orEmpty()
        synchronized(this) {
            runCatching {
                if (target.length() > MAX_BYTES) {
                    val old = File(target.path + ".1")
                    old.delete(); target.renameTo(old)
                }
                target.appendText("${LocalDateTime.now().format(TIME)} $tag: $message$cause\n")
            }
        }
    }
}
