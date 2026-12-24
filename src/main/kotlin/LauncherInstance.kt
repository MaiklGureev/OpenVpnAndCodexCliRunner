package ru.gureev

import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration

internal class LauncherInstance private constructor(
    private val channel: FileChannel,
    private val activation: Path,
) : AutoCloseable {
    fun takeActivationRequest(): Boolean = Files.deleteIfExists(activation)

    override fun close() = channel.close()

    companion object {
        fun open(directory: Path, handoffTimeout: Duration = Duration.ZERO): LauncherInstance? {
            Files.createDirectories(directory)
            val activation = directory.resolve("show-window.request")
            val channel = FileChannel.open(directory.resolve("launcher.lock"), CREATE, WRITE)
            try {
                val start = System.nanoTime()
                do {
                    val locked = try {
                        channel.tryLock() != null
                    } catch (_: OverlappingFileLockException) {
                        false
                    }
                    if (locked) return LauncherInstance(channel, activation)
                    if (System.nanoTime() - start >= handoffTimeout.toNanos()) break
                    Thread.sleep(100)
                } while (true)
                try {
                    Files.createFile(activation)
                } catch (_: FileAlreadyExistsException) {
                    // The running instance already has a pending request.
                }
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
            channel.close()
            return null
        }
    }
}
