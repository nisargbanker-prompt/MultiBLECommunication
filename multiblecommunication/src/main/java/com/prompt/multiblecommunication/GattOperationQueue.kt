package com.prompt.multiblecommunication

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-device serialized FIFO queue for asynchronous Android BLE GATT operations.
 *
 * Android's BluetoothGatt only permits one in-flight GATT operation per connection at a time.
 * Giving each connected device its own [GattOperationQueue] allows multiple BLE devices to
 * communicate in parallel while strictly serializing operations on each individual link.
 */
internal class GattOperationQueue(
    private val deviceTag: String,
    private val scope: CoroutineScope,
    private val operationTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE
) {

    internal data class GattOperation(
        val id: Long,
        val name: String,
        val expectsCallback: Boolean = true,
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        val onTimeoutOrFailure: (() -> Unit)? = null,
        val execute: () -> Boolean
    )

    private val lock = Any()
    private val queue = ArrayDeque<GattOperation>()
    private val nextId = AtomicLong(0L)

    private var activeOperation: GattOperation? = null
    private var timeoutJob: Job? = null
    private var isClosed = false

    val pendingCount: Int
        get() = synchronized(lock) { queue.size + if (activeOperation != null) 1 else 0 }

    fun enqueue(
        name: String,
        expectsCallback: Boolean = true,
        timeoutMs: Long = operationTimeoutMs,
        onTimeoutOrFailure: (() -> Unit)? = null,
        execute: () -> Boolean
    ): Boolean {
        val op = GattOperation(
            id = nextId.incrementAndGet(),
            name = name,
            expectsCallback = expectsCallback,
            timeoutMs = timeoutMs,
            onTimeoutOrFailure = onTimeoutOrFailure,
            execute = execute
        )
        val shouldDrain = synchronized(lock) {
            if (isClosed) {
                return false
            }
            if (queue.size >= maxQueueSize) {
                logWarning("[$deviceTag] Queue full ($maxQueueSize); dropping operation '$name'")
                return false
            }
            queue.addLast(op)
            activeOperation == null
        }
        if (shouldDrain) {
            drainNext()
        }
        return true
    }

    /**
     * Marks the currently executing GATT operation as finished and starts the next queued one.
     *
     * When [expectedNamePrefix] is provided, late callbacks from a previously timed-out operation
     * will not accidentally complete a newer unrelated in-flight operation.
     */
    fun onOperationCompleted(expectedNamePrefix: String? = null) {
        val shouldDrain = synchronized(lock) {
            val current = activeOperation
            if (isClosed || current == null) {
                false
            } else if (expectedNamePrefix != null && !current.name.startsWith(expectedNamePrefix)) {
                logWarning(
                    "[$deviceTag] Ignoring late/mismatched callback '$expectedNamePrefix' while '${current.name}' is active"
                )
                false
            } else {
                timeoutJob?.cancel()
                timeoutJob = null
                activeOperation = null
                queue.isNotEmpty()
            }
        }
        if (shouldDrain) {
            drainNext()
        }
    }

    /**
     * Cancels any active timeout, drops all pending operations, and prevents further execution.
     */
    fun clear() {
        synchronized(lock) {
            isClosed = true
            timeoutJob?.cancel()
            timeoutJob = null
            activeOperation = null
            queue.clear()
        }
    }

    private fun drainNext() {
        while (true) {
            val opToRun = synchronized(lock) {
                if (isClosed || activeOperation != null) return
                val next = queue.pollFirst() ?: return
                activeOperation = next
                if (next.expectsCallback && next.timeoutMs > 0L) {
                    startTimeoutLocked(next)
                }
                next
            }

            val started = try {
                opToRun.execute()
            } catch (t: Throwable) {
                logError("[$deviceTag] Operation '${opToRun.name}' threw: ${t.message}")
                false
            }

            if (!started) {
                val callbackToInvoke = synchronized(lock) {
                    if (activeOperation?.id == opToRun.id) {
                        timeoutJob?.cancel()
                        timeoutJob = null
                        activeOperation = null
                        opToRun.onTimeoutOrFailure
                    } else {
                        null
                    }
                }
                if (callbackToInvoke != null) {
                    try {
                        callbackToInvoke.invoke()
                    } catch (t: Throwable) {
                        logError("[$deviceTag] onTimeoutOrFailure for '${opToRun.name}' threw: ${t.message}")
                    }
                }
                val hasMore = synchronized(lock) { !isClosed && activeOperation == null && queue.isNotEmpty() }
                if (!hasMore) return
            } else if (!opToRun.expectsCallback) {
                val hasMore = synchronized(lock) {
                    if (activeOperation?.id == opToRun.id) {
                        timeoutJob?.cancel()
                        timeoutJob = null
                        activeOperation = null
                    }
                    !isClosed && activeOperation == null && queue.isNotEmpty()
                }
                if (!hasMore) return
            } else {
                return
            }
        }
    }

    private fun startTimeoutLocked(op: GattOperation) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(op.timeoutMs)
            var timedOut = false
            synchronized(lock) {
                if (!isClosed && activeOperation?.id == op.id) {
                    timedOut = true
                    timeoutJob = null
                    activeOperation = null
                }
            }
            if (timedOut) {
                logWarning("[$deviceTag] Operation '${op.name}' timed out after ${op.timeoutMs}ms")
                try {
                    op.onTimeoutOrFailure?.invoke()
                } catch (t: Throwable) {
                    logError("[$deviceTag] Timeout callback for '${op.name}' threw: ${t.message}")
                }
                drainNext()
            }
        }
    }

    private fun logWarning(message: String) {
        try {
            DLog.w(TAG, message)
        } catch (_: Throwable) {
            // Ignored in JVM unit tests where android.util.Log is stubbed
        }
    }

    private fun logError(message: String) {
        try {
            DLog.e(TAG, message)
        } catch (_: Throwable) {
            // Ignored in JVM unit tests where android.util.Log is stubbed
        }
    }

    companion object {
        private const val TAG = "GattOperationQueue"
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val DEFAULT_MAX_QUEUE_SIZE = 256
        const val DEFAULT_ATT_MTU = 23
        const val ATT_OVERHEAD_BYTES = 3
        const val MIN_PAYLOAD_BYTES = DEFAULT_ATT_MTU - ATT_OVERHEAD_BYTES

        /**
         * Splits [payload] into MTU-safe chunks.
         * ATT write requests have a 3-byte header, so max payload per packet is `max(20, mtu - 3)`.
         */
        fun chunkPayload(payload: ByteArray, mtu: Int): List<ByteArray> {
            val maxChunkSize = maxOf(MIN_PAYLOAD_BYTES, mtu - ATT_OVERHEAD_BYTES)
            if (payload.size <= maxChunkSize) {
                return listOf(payload)
            }
            val chunkCount = (payload.size + maxChunkSize - 1) / maxChunkSize
            val chunks = ArrayList<ByteArray>(chunkCount)
            var offset = 0
            while (offset < payload.size) {
                val end = minOf(offset + maxChunkSize, payload.size)
                chunks.add(payload.copyOfRange(offset, end))
                offset = end
            }
            return chunks
        }
    }
}
