// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaDataSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A [file] that `MediaPlayer` plays while it is still being written, for the preview of a song that comes over
 * HLS (#30): the platform's own HLS player doesn't read playlists of MP4 segments, but plays the same segments
 * appended. Whoever writes the file says when it is [complete] or [failed].
 */
class GrowingFile(private val file: File) : MediaDataSource() {
    private enum class State { Growing, Complete, Failed, Closed }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var state = State.Growing
    private var wanted = 0L

    fun complete() = end(State.Complete)

    /** What is there still plays; reading further fails. */
    fun failed() = end(State.Failed)

    private fun end(how: State) = lock.withLock {
        if (state == State.Growing) state = how
        changed.signalAll()
    }

    /** Waits, interruptibly, while the file is more than [bytes] ahead of what was read: a song only listened into needn't come whole. */
    fun awaitDemand(bytes: Long = AHEAD_BYTES) = lock.withLock {
        while (state == State.Growing && file.length() - wanted > bytes) changed.await()
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        lock.withLock {
            wanted = maxOf(wanted, position + size)
            changed.signalAll()
            // The writer needn't say when there is more.
            while (state == State.Growing && file.length() <= position) changed.await(POLL_MS, TimeUnit.MILLISECONDS)
            if (state == State.Closed) return -1
            if (state == State.Failed && file.length() <= position) throw IOException("$file ends early")
        }
        if (size == 0) return 0
        return RandomAccessFile(file, "r").use {
            it.seek(position)
            it.read(buffer, offset, size)
        }
    }

    override fun getSize(): Long = lock.withLock { if (state == State.Complete) file.length() else -1 }

    /** Ends a read that waits, so the player can be released. */
    override fun close() = lock.withLock {
        state = State.Closed
        changed.signalAll()
    }

    private companion object {
        const val AHEAD_BYTES = 4L shl 20
        const val POLL_MS = 50L
    }
}
