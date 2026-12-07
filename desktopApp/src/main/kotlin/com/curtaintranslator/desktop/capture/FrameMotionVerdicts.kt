package com.curtaintranslator.desktop.capture

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Whole-frame "same pixels" verdicts shared by the scan actor, its stale OCR results and the EDT freshness
 * check. A full-monitor comparison costs ~2 ms; each recent (from, to) pair, in either order, is compared at
 * most once, also when two threads ask for it at the same time. Entries hold weak references, so a verdict
 * never keeps a frame alive. Thread-safe: the list is guarded by this object's monitor and the comparison
 * itself runs outside it, inside the entry's synchronized lazy.
 */
internal class FrameMotionVerdicts(private val capacity: Int = 8) {
    private class Entry(from: Probe, to: Probe, val same: Lazy<Boolean>) {
        private val a = WeakReference(from)
        private val b = WeakReference(to)
        fun of(x: Probe, y: Probe): Boolean {
            val p = a.get()
            val q = b.get()
            return (p === x && q === y) || (p === y && q === x)
        }
    }

    private val recent = ArrayDeque<Entry>()
    private val comparisons = AtomicLong()

    /** Whole-frame comparisons actually performed. */
    val compared: Long get() = comparisons.get()

    fun identical(from: Probe, to: Probe): Boolean {
        if (from === to) return true
        if (!from.frame.sameGeometry(to.frame)) return false
        val entry = synchronized(this) {
            recent.firstOrNull { it.of(from,to) } ?: Entry(from,to,lazy {
                comparisons.incrementAndGet()
                IncrementalOcr.samePixels(from.frame.image,to.frame.image)
            }).also {
                recent.addFirst(it)
                if (recent.size > capacity) recent.removeLast()
            }
        }
        return entry.same.value
    }
}
