package com.example

/**
 * Merges bytes arriving on the USB read thread into as few WebView deliveries as
 * possible, without adding latency.
 *
 * The first chunk schedules a flush on the UI thread right away. Chunks that arrive
 * before that flush runs are appended to the same buffer and go out with it. So an
 * idle link delivers each chunk immediately, and a busy one batches naturally to the
 * rate the UI thread can absorb (the old 12 ms debounce restarted on every chunk and
 * could hold data back for as long as the stream kept flowing).
 */
class RxCoalescer(
    private val post: (Runnable) -> Unit,
    private val deliver: (ByteArray) -> Unit,
) {
    private val lock = Any()
    private var buffer = ByteArray(16 * 1024)
    private var size = 0
    private var flushPosted = false

    private val flush = Runnable {
        val out = synchronized(lock) {
            flushPosted = false
            if (size == 0) return@Runnable
            buffer.copyOf(size).also { size = 0 }
        }
        deliver(out)
    }

    /** Copies `data[0 until length]`; safe to call from any thread. */
    fun append(data: ByteArray, length: Int) {
        if (length <= 0) return
        val schedule = synchronized(lock) {
            if (size + length > buffer.size) {
                buffer = buffer.copyOf(maxOf(buffer.size * 2, size + length))
            }
            System.arraycopy(data, 0, buffer, size, length)
            size += length
            if (flushPosted) {
                false
            } else {
                flushPosted = true
                true
            }
        }
        if (schedule) post(flush)
    }

    /** Drops anything not yet delivered (e.g. after the port closes). */
    fun clear() {
        synchronized(lock) { size = 0 }
    }
}
