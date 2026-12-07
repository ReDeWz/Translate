package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.service.TranslationRoute
import com.curtaintranslator.desktop.util.ReadingLog
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Disk tier for the queue's TranslationCache. Callers pass already normalized source text.
 * Only the worker touches the filesystem; a cold lookup is allowed to miss, so [preload] it at
 * launch and let callers wait on [isLoading] / [awaitLoaded] briefly instead. */
internal class PersistentTranslationCache(
    private val directory: Path,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxEntries: Int = 50_000,
    private val maxBytes: Int = 20_000_000,
    private val beforeLoad: suspend () -> Unit = {},
) {
    private val file = directory.resolve("translations.bin")
    private val lock = Any()
    private var index = Index()
    private var started = false
    @Volatile private var loading = false
    private val loaded = CompletableDeferred<Unit>()
    private var dirty = false
    private var touched = false
    private var hits = 0L
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val closing = CompletableDeferred<Unit>()
    private val worker = CoroutineScope(ioDispatcher).launch(start = CoroutineStart.LAZY) {
        try {
            runWorker()
        } finally {
            // Whoever waits for the load must never outlive a worker that stopped before it.
            finishLoad()
        }
    }

    /** A snapshot that cannot be read as written. [reason] is our own token, never file content. */
    private class CorruptSnapshotException(val reason: String) : IOException()

    init {
        require(maxEntries > 0 && maxBytes in HEADER_BYTES..MAX_READ_BYTES)
    }

    private inner class Index {
        // Snapshot order is least to most recently used, including across restarts.
        val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
        var bytes = HEADER_BYTES
            private set
        var compacted = false
            private set

        fun put(key: String, value: ByteArray) {
            if (value.size > maxBytes - HEADER_BYTES - ROW_OVERHEAD) {
                compacted = true
                return
            }
            entries.put(key, value)?.let { bytes -= ROW_OVERHEAD + it.size }
            bytes += ROW_OVERHEAD + value.size
            val oldest = entries.values.iterator()
            while (entries.size > maxEntries || bytes > maxBytes) {
                bytes -= ROW_OVERHEAD + oldest.next().size
                oldest.remove()
                compacted = true
            }
        }
    }

    fun get(route: TranslationRoute, normalized: String): String? {
        val value = synchronized(lock) {
            if (closing.isCompleted) return null
            startLocked()
            if (index.entries.isEmpty()) return null
            (index.entries[key(route, normalized)] ?: return null).also {
                hits++
                touched = true
                changes.trySend(Unit)
            }
        }
        return value.toString(Charsets.UTF_8)
    }

    // Only successful non-identity provider results reach this method.
    fun put(route: TranslationRoute, normalized: String, translated: String) {
        val bytes = translated.toByteArray(Charsets.UTF_8)
        if (bytes.size > maxBytes - HEADER_BYTES - ROW_OVERHEAD) return
        val key = key(route, normalized)
        synchronized(lock) {
            if (closing.isCompleted) return
            index.put(key, bytes)
            dirty = true
            startLocked()
            changes.trySend(Unit)
        }
    }

    private fun startLocked() {
        if (!started) {
            started = true
            loading = true
            worker.start()
        }
    }

    private fun finishLoad() {
        loading = false
        loaded.complete(Unit)
    }

    /** True from the first [preload], [get] or [put] until the snapshot on disk is merged in. */
    val isLoading: Boolean get() = loading

    /** Starts loading the snapshot now (at app launch) instead of on the first lookup. */
    fun preload() {
        synchronized(lock) { if (!closing.isCompleted) startLocked() }
    }

    /** Returns once the load has finished, failed or been abandoned. Call only after the load started. */
    suspend fun awaitLoaded() = loaded.await()

    // Wait on a separate worker, not a blocking filesystem operation on the closing thread.
    suspend fun flushAndClose(timeoutMs: Long = 250) {
        val shouldWait = synchronized(lock) {
            closing.complete(Unit)
            changes.close()
            started
        }
        if (!shouldWait || withTimeoutOrNull(timeoutMs) { worker.join(); true } != true) worker.cancel()
    }

    private suspend fun runWorker() {
        beforeLoad()
        val loadStart = System.nanoTime()
        var rewrite = false
        var ok = true
        var fileBytes = 0L
        val loaded = try {
            read().also { fileBytes = it.second }.first
        } catch (_: NoSuchFileException) {
            Index()
        } catch (e: IOException) {
            // An unreadable snapshot is replaced; say so instead of silently starting empty.
            val reason = when (e) {
                is CorruptSnapshotException -> e.reason
                is EOFException -> "truncated"
                else -> "read_error"
            }
            ReadingLog.event("event=translation_disk_cache_reset reason=$reason")
            rewrite = true
            ok = false
            Index()
        } catch (_: SecurityException) {
            ok = false
            Index()
        }
        val loadedCount = loaded.entries.size
        synchronized(lock) {
            // Provider replies during a cold load take precedence over the old snapshot.
            rewrite = rewrite || loaded.compacted
            for ((key, value) in index.entries) loaded.put(key, value)
            index = loaded
            dirty = dirty || rewrite
        }
        finishLoad()
        ReadingLog.event("event=translation_disk_cache_load entries=$loadedCount bytes=$fileBytes " +
            "ms=${(System.nanoTime() - loadStart) / 1_000_000} ok=$ok")

        var writes = 0
        fun logCounts() {
            val hitCount = synchronized(lock) { hits }
            ReadingLog.event("event=translation_disk_cache loaded=$loadedCount hits=$hitCount writes=$writes bytes=$fileBytes")
        }
        fun flush(atShutdown: Boolean) {
            val snapshot = synchronized(lock) {
                if (!dirty && !(atShutdown && touched)) return
                dirty = false
                touched = false
                index.bytes to index.entries.map { it.key to it.value }
            }
            try {
                write(snapshot.second)
                fileBytes = snapshot.first.toLong()
                writes++
            } catch (e: Exception) {
                if (e !is IOException && e !is SecurityException) throw e
                // Stay dirty: the next change or the shutdown flush tries again.
                synchronized(lock) { dirty = true }
                ReadingLog.event("event=translation_disk_cache_write_failed type=${e.javaClass.simpleName}")
            }
        }
        logCounts()
        if (rewrite) changes.trySend(Unit)
        for (ignored in changes) {
            if (!closing.isCompleted) withTimeoutOrNull(1_000L) { closing.await() }
            currentCoroutineContext().ensureActive()
            flush(atShutdown = closing.isCompleted)
            logCounts()
        }
        currentCoroutineContext().ensureActive()
        flush(atShutdown = true)
        logCounts()
    }

    private fun read(): Pair<Index, Long> {
        val size = Files.size(file)
        if (size !in HEADER_BYTES.toLong()..MAX_READ_BYTES.toLong()) throw CorruptSnapshotException("size")
        val checked = CheckedInputStream(BufferedInputStream(Files.newInputStream(file)), CRC32())
        return DataInputStream(checked).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != VERSION) throw CorruptSnapshotException("format")
            val count = input.readInt()
            var remaining = size - HEADER_BYTES
            if (count < 0 || count > remaining / ROW_OVERHEAD) throw CorruptSnapshotException("count")
            val result = Index()
            repeat(count) {
                val key = String(input.readNBytes(KEY_BYTES), Charsets.US_ASCII)
                val length = input.readInt()
                remaining -= ROW_OVERHEAD
                if (key.length != KEY_BYTES || length <= 0 || length > remaining) throw CorruptSnapshotException("row")
                val value = ByteArray(length)
                input.readFully(value)
                remaining -= length
                result.put(key, value)
            }
            val checksum = checked.checksum.value.toInt()
            if (remaining != 0L || input.readInt() != checksum || input.read() != -1) {
                throw CorruptSnapshotException("checksum")
            }
            result to size
        }
    }

    private fun write(entries: List<Pair<String, ByteArray>>) {
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, "translations-", ".tmp")
        try {
            val checked = CheckedOutputStream(BufferedOutputStream(Files.newOutputStream(temporary)), CRC32())
            DataOutputStream(checked).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeInt(entries.size)
                for ((key, value) in entries) {
                    output.write(key.toByteArray(Charsets.US_ASCII))
                    output.writeInt(value.size)
                    output.write(value)
                }
                output.writeInt(checked.checksum.value.toInt())
            }
            try {
                Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, file, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private companion object {
        const val MAGIC = 0x43545243
        const val VERSION = 1
        const val HEADER_BYTES = 16
        const val MAX_READ_BYTES = 64_000_000
        const val KEY_BYTES = 64
        const val ROW_OVERHEAD = KEY_BYTES + 4

        fun key(route: TranslationRoute, text: String): String {
            // Length framing prevents aliasing fields; the digest avoids storing raw source OCR.
            val fields = listOf(route.source, route.target, route.engine.name, route.model, text)
            val framed = fields.joinToString("") { "${it.length}:$it" }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(framed.toByteArray(Charsets.UTF_8)))
        }
    }
}
