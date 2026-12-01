package org.maplibre.navigation.android.example.visteon.ble

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serialized GATT operation queue ensuring Android BLE receives at most one
 * in-flight operation at a time, with bounded backlog, stale telemetry shedding,
 * callback completion, and timeout watchdog protection.
 */
class BleGattOperationQueue(
    private val maxQueueSize: Int = VisteonBleConstants.MAX_GATT_QUEUE_SIZE,
    private val operationTimeoutMs: Long = VisteonBleConstants.GATT_OP_TIMEOUT_MS,
    private val onErrorEvent: (String) -> Unit = {}
) {
    enum class Priority {
        CONTROL,    // MTU, service discovery, CCCD subscribe, command responses, device info
        TELEMETRY   // Nav telemetry packets (coalesceable/droppable under backpressure)
    }

    data class QueuedOperation(
        val id: Int,
        val tag: String,
        val priority: Priority,
        val execute: () -> Boolean,
        val onDone: (success: Boolean) -> Unit = {}
    )

    private val nextId = AtomicInteger(1)
    private val queue = ArrayDeque<QueuedOperation>()
    private var activeOp: QueuedOperation? = null
    private var activeTimeoutFuture: ScheduledFuture<*>? = null
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "VisteonBleGattQueue").apply { isDaemon = true }
    }

    @Synchronized
    fun enqueue(
        tag: String,
        priority: Priority = Priority.CONTROL,
        execute: () -> Boolean,
        onDone: (Boolean) -> Unit = {}
    ): Boolean {
        if (queue.size >= maxQueueSize) {
            if (priority == Priority.TELEMETRY) {
                // Shed oldest stale telemetry entry if queue is saturated, or drop incoming
                val dropped = removeOldestTelemetryLocked()
                if (!dropped) {
                    onErrorEvent("GATT queue full ($maxQueueSize); dropped telemetry '$tag'")
                    return false
                }
            } else {
                // Make room for higher-priority CONTROL op by shedding telemetry first
                if (!removeOldestTelemetryLocked()) {
                    onErrorEvent("GATT queue saturated ($maxQueueSize); rejected control '$tag'")
                    return false
                }
            }
        }

        val op = QueuedOperation(
            id = nextId.getAndIncrement(),
            tag = tag,
            priority = priority,
            execute = execute,
            onDone = onDone
        )
        queue.addLast(op)
        drainLocked()
        return true
    }

    /**
     * Must be called from the matching BluetoothGattCallback completion callback
     * (onMtuChanged, onServicesDiscovered, onCharacteristicWrite, onDescriptorWrite, onCharacteristicRead).
     */
    fun onOperationCompleted(success: Boolean, detail: String = "") {
        val completed: QueuedOperation
        synchronized(this) {
            completed = activeOp ?: return
            activeTimeoutFuture?.cancel(false)
            activeTimeoutFuture = null
            activeOp = null
        }

        if (!success && detail.isNotBlank()) {
            onErrorEvent("GATT op '${completed.tag}' failed: $detail")
        }
        try {
            completed.onDone(success)
        } finally {
            synchronized(this) {
                drainLocked()
            }
        }
    }

    @Synchronized
    fun clear() {
        activeTimeoutFuture?.cancel(false)
        activeTimeoutFuture = null
        val pendingActive = activeOp
        activeOp = null
        val remaining = queue.toList()
        queue.clear()

        pendingActive?.onDone(false)
        remaining.forEach { it.onDone(false) }
    }

    @Synchronized
    fun pendingCount(): Int = queue.size + if (activeOp != null) 1 else 0

    private fun drainLocked() {
        while (activeOp == null && queue.isNotEmpty()) {
            val next = queue.removeFirst()
            activeOp = next
            val started = try {
                next.execute()
            } catch (t: Throwable) {
                onErrorEvent("GATT op '${next.tag}' threw: ${t.message}")
                false
            }

            if (!started) {
                activeOp = null
                onErrorEvent("GATT op '${next.tag}' failed to initiate")
                next.onDone(false)
                continue
            }

            val expectedId = next.id
            activeTimeoutFuture = scheduler.schedule({
                onOperationTimeout(expectedId)
            }, operationTimeoutMs, TimeUnit.MILLISECONDS)
            return
        }
    }

    private fun onOperationTimeout(opId: Int) {
        val timedOut: QueuedOperation
        synchronized(this) {
            val current = activeOp ?: return
            if (current.id != opId) return
            activeTimeoutFuture = null
            activeOp = null
            timedOut = current
        }
        onErrorEvent("GATT op '${timedOut.tag}' timed out after ${operationTimeoutMs}ms")
        timedOut.onDone(false)
        synchronized(this) {
            drainLocked()
        }
    }

    private fun removeOldestTelemetryLocked(): Boolean {
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().priority == Priority.TELEMETRY) {
                iterator.remove()
                return true
            }
        }
        return false
    }
}
