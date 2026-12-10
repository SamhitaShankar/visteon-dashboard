package org.maplibre.navigation.android.example.visteon.ble

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serialized GATT operation queue ensuring Android BLE receives at most one
 * in-flight operation at a time, with atomic multi-fragment message integrity,
 * acknowledgement priority, bounded capacity, callback completion, and timeout protection.
 */
class BleGattOperationQueue(
    private val maxQueueSize: Int = VisteonBleConstants.MAX_GATT_QUEUE_SIZE,
    private val operationTimeoutMs: Long = VisteonBleConstants.GATT_OP_TIMEOUT_MS,
    private val onErrorEvent: (String) -> Unit = {}
) {
    enum class Priority {
        CONTROL,      // MTU, service discovery, CCCD subscribe, command responses, device info
        TELEMETRY,    // Nav telemetry (and media_state) packets
        NOTIFICATION, // Call alerts & message notifications (preempts ROUTE/ARTWORK without starving nav/control)
        ROUTE,        // Paced route polyline chunks (preempts ARTWORK without blocking nav/control/notifications)
        ARTWORK       // Lowest priority: bounded chunked album artwork transfers
    }

    data class QueuedOperation(
        val id: Int,
        val tag: String,
        val priority: Priority,
        val groupId: Int? = null,
        val timeoutMs: Long,
        val execute: () -> Boolean,
        val onDone: (success: Boolean) -> Unit = {}
    )

    private val nextId = AtomicInteger(1)
    private val queue = ArrayDeque<QueuedOperation>()
    private var activeOp: QueuedOperation? = null
    private var activeTimeoutFuture: ScheduledFuture<*>? = null

    // Tracks any fragmented message currently in progress so it is never torn mid-transfer
    private var startedActiveGroupId: Int? = null
    private val abortedGroupIds = ArrayDeque<Int>()
    private var droppedGroupOrOpCount: Long = 0L
    private var failedOrTimedOutCount: Long = 0L

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "VisteonBleGattQueue").apply { isDaemon = true }
    }

    @Synchronized
    fun enqueue(
        tag: String,
        priority: Priority = Priority.CONTROL,
        groupId: Int? = null,
        timeoutMs: Long? = null,
        execute: () -> Boolean,
        onDone: (Boolean) -> Unit = {}
    ): Boolean {
        return enqueueAtomicGroup(
            priority = priority,
            groupId = groupId,
            operations = listOf(GroupItem(tag, execute, onDone, timeoutMs))
        )
    }

    data class GroupItem(
        val tag: String,
        val execute: () -> Boolean,
        val onDone: (Boolean) -> Unit = {},
        val timeoutMs: Long? = null
    )

    /**
     * Enqueues all fragments of a multi-packet message atomically.
     * Under congestion, sheds only entire *unstarted* older telemetry groups, never
     * partially discarding an in-flight/started fragmented message.
     * [Priority.CONTROL] items are inserted after any remaining fragments of the currently
     * started telemetry group and ahead of unstarted telemetry groups.
     */
    @Synchronized
    fun enqueueAtomicGroup(
        priority: Priority,
        groupId: Int? = null,
        operations: List<GroupItem>
    ): Boolean {
        if (operations.isEmpty()) return true
        if (operations.size > maxQueueSize) {
            onErrorEvent("GATT atomic group (${operations.size} ops) exceeds queue max ($maxQueueSize)")
            operations.forEach { it.onDone(false) }
            return false
        }

        while (queue.size + operations.size > maxQueueSize) {
            if (!shedOldestUnstartedTelemetryGroupLocked()) {
                val label = operations.first().tag
                onErrorEvent("GATT queue saturated ($maxQueueSize); rejected '$label' (${operations.size} ops)")
                operations.forEach { it.onDone(false) }
                return false
            }
        }

        val queuedOps = operations.map { item ->
            QueuedOperation(
                id = nextId.getAndIncrement(),
                tag = item.tag,
                priority = priority,
                groupId = groupId,
                timeoutMs = item.timeoutMs ?: operationTimeoutMs,
                execute = item.execute,
                onDone = item.onDone
            )
        }

        if (priority == Priority.CONTROL) {
            insertControlGroupWithPriorityLocked(queuedOps)
        } else if (priority == Priority.TELEMETRY || priority == Priority.NOTIFICATION || priority == Priority.ROUTE) {
            insertBeforeLowerPrioritiesLocked(priority, queuedOps)
        } else {
            queuedOps.forEach { queue.addLast(it) }
        }

        drainLocked()
        return true
    }

    /**
     * Must be called from the matching BluetoothGattCallback completion callback.
     */
    fun onOperationCompleted(success: Boolean, detail: String = "") {
        val completed: QueuedOperation
        synchronized(this) {
            completed = activeOp ?: return
            activeTimeoutFuture?.cancel(false)
            activeTimeoutFuture = null
            activeOp = null
            if (!success && completed.groupId != null) {
                markGroupAbortedLocked(completed.groupId)
            }
            if (!success) {
                failedOrTimedOutCount++
            }
            updateStartedGroupStateLocked(completed.groupId)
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
        startedActiveGroupId = null
        abortedGroupIds.clear()
        val remaining = queue.toList()
        queue.clear()

        pendingActive?.onDone(false)
        remaining.forEach { it.onDone(false) }
    }

    @Synchronized
    fun pendingCount(): Int = queue.size + if (activeOp != null) 1 else 0

    @Synchronized
    fun droppedCount(): Long = droppedGroupOrOpCount

    @Synchronized
    fun errorCount(): Long = failedOrTimedOutCount

    private fun drainLocked() {
        while (activeOp == null && queue.isNotEmpty()) {
            val next = queue.removeFirst()

            if (next.groupId != null && abortedGroupIds.contains(next.groupId)) {
                updateStartedGroupStateLocked(next.groupId)
                next.onDone(false)
                continue
            }

            if (next.groupId != null) {
                startedActiveGroupId = next.groupId
            }

            activeOp = next
            val started = try {
                next.execute()
            } catch (t: Throwable) {
                onErrorEvent("GATT op '${next.tag}' threw: ${t.message}")
                false
            }

            if (!started) {
                activeOp = null
                failedOrTimedOutCount++
                onErrorEvent("GATT op '${next.tag}' failed to initiate")
                if (next.groupId != null) {
                    markGroupAbortedLocked(next.groupId)
                }
                updateStartedGroupStateLocked(next.groupId)
                next.onDone(false)
                continue
            }

            val expectedId = next.id
            activeTimeoutFuture = scheduler.schedule({
                onOperationTimeout(expectedId)
            }, next.timeoutMs, TimeUnit.MILLISECONDS)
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
            if (timedOut.groupId != null) {
                markGroupAbortedLocked(timedOut.groupId)
            }
            failedOrTimedOutCount++
            updateStartedGroupStateLocked(timedOut.groupId)
        }
        onErrorEvent("GATT op '${timedOut.tag}' timed out after ${timedOut.timeoutMs}ms")
        timedOut.onDone(false)
        synchronized(this) {
            drainLocked()
        }
    }

    private fun insertControlGroupWithPriorityLocked(controlOps: List<QueuedOperation>) {
        // Preserve FIFO order relative to existing CONTROL ops AND remaining fragments of any
        // already-started multi-packet group, while preempting all unstarted lower-priority groups.
        val list = queue.toMutableList()
        var insertIndex = 0
        for (i in list.indices) {
            val existing = list[i]
            val belongsToStartedGroup = existing.groupId != null && existing.groupId == startedActiveGroupId
            if (existing.priority == Priority.CONTROL || belongsToStartedGroup) {
                insertIndex = i + 1
            } else {
                break
            }
        }
        list.addAll(insertIndex, controlOps)
        queue.clear()
        queue.addAll(list)
    }

    private fun insertBeforeLowerPrioritiesLocked(priority: Priority, ops: List<QueuedOperation>) {
        // Place ahead of any unstarted lower-priority operations while never splitting an active group
        val list = queue.toMutableList()
        var insertIndex = 0
        for (i in list.indices) {
            val existing = list[i]
            val belongsToStartedGroup = existing.groupId != null && existing.groupId == startedActiveGroupId
            if (existing.priority.ordinal <= priority.ordinal || belongsToStartedGroup) {
                insertIndex = i + 1
            } else {
                break
            }
        }
        list.addAll(insertIndex, ops)
        queue.clear()
        queue.addAll(list)
    }

    private fun shedOldestUnstartedTelemetryGroupLocked(): Boolean {
        val protectedGroupId = startedActiveGroupId
        val activeGroupId = activeOp?.groupId

        // Shed lowest-priority unstarted entire groups first: ARTWORK -> ROUTE -> TELEMETRY.
        // Never shed partial fragments of an already-started group or NOTIFICATION/CONTROL ops.
        val candidate = listOf(Priority.ARTWORK, Priority.ROUTE, Priority.TELEMETRY)
            .firstNotNullOfOrNull { targetPriority ->
                queue.firstOrNull { op ->
                    op.priority == targetPriority &&
                        op.id != activeOp?.id &&
                        (op.groupId == null || (op.groupId != protectedGroupId && op.groupId != activeGroupId))
                }
            } ?: return false

        val shedOps = mutableListOf<QueuedOperation>()
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val matches = if (candidate.groupId != null) {
                item.priority == candidate.priority && item.groupId == candidate.groupId
            } else {
                item.id == candidate.id
            }
            if (matches) {
                iterator.remove()
                shedOps.add(item)
            }
        }
        if (shedOps.isNotEmpty()) {
            droppedGroupOrOpCount++
            shedOps.forEach { it.onDone(false) }
        }
        return shedOps.isNotEmpty()
    }

    private fun updateStartedGroupStateLocked(groupId: Int?) {
        if (groupId == null || startedActiveGroupId != groupId) return
        val activeStillInGroup = activeOp?.groupId == groupId
        val moreQueuedInGroup = queue.any { it.groupId == groupId }
        if (!activeStillInGroup && !moreQueuedInGroup) {
            startedActiveGroupId = null
        }
    }

    private fun markGroupAbortedLocked(groupId: Int) {
        if (!abortedGroupIds.contains(groupId)) {
            abortedGroupIds.addLast(groupId)
            while (abortedGroupIds.size > 32) {
                abortedGroupIds.removeFirst()
            }
        }
    }
}
