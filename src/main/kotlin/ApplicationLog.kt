package ru.gureev

import java.io.Closeable
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.logging.FileHandler
import java.util.logging.Formatter
import java.util.logging.Level
import java.util.logging.LogRecord

internal object ApplicationLog {
    val directory: Path get() = appDataDirectory().resolve("logs")
    private val sink by lazy {
        runCatching {
            DiskLog(directory).also { log ->
                Runtime.getRuntime().addShutdownHook(Thread(log::close, "launcher-log-shutdown"))
            }
        }.onFailure {
            System.err.println("Cannot open the launcher log: ${it.message}")
        }.getOrNull()
    }

    fun info(message: String) = sink?.write(message, Level.INFO)
    fun failure(message: String, error: Throwable) = sink?.write(message, Level.SEVERE, error)
}

internal class DiskLog(directory: Path) : Closeable {
    private val handler = FileHandler(
        Files.createDirectories(directory).toString().replace("%", "%%") + File.separator + "launcher-%g.log",
        1_048_576,
        3,
        true,
    ).apply {
        encoding = "UTF-8"
        formatter = object : Formatter() {
            override fun format(record: LogRecord): String = buildString {
                append(timestamp.format(record.instant))
                append(" [").append(record.level.name).append("] ")
                appendLine(redactLog(record.message))
                record.thrown?.let { problem ->
                    val stack = StringWriter()
                    PrintWriter(stack).use(problem::printStackTrace)
                    append(redactLog(stack.toString()))
                }
            }
        }
    }

    fun write(message: String, level: Level, error: Throwable? = null) {
        handler.publish(LogRecord(level, message).apply { thrown = error })
    }

    override fun close() = handler.close()

    companion object {
        private val timestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX").withZone(ZoneId.systemDefault())
    }
}

private val sensitiveOption = Regex("""(?i)\bauth-token(?:-user)?(?:\s+|=)[^,\r\n]+""")

internal fun redactLog(line: String): String = sensitiveOption.replace(line, "auth-token [скрыто]")
