package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BleGattOperationQueueTest {

    @Test
    fun `operations execute serially and await callback completion`() {
        val queue = BleGattOperationQueue(maxQueueSize = 10, operationTimeoutMs = 2000L)
        val started = CopyOnWriteArrayList<String>()
        val completed = CopyOnWriteArrayList<String>()

        queue.enqueue("op1", BleGattOperationQueue.Priority.CONTROL, execute = {
            started.add("op1")
            true
        }, onDone = { ok -> if (ok) completed.add("op1") })

        queue.enqueue("op2", BleGattOperationQueue.Priority.CONTROL, execute = {
            started.add("op2")
            true
        }, onDone = { ok -> if (ok) completed.add("op2") })

        // op2 must NOT start until op1 callback fires
        assertEquals(listOf("op1"), started.toList())
        assertTrue(completed.isEmpty())

        queue.onOperationCompleted(true)
        assertEquals(listOf("op1", "op2"), started.toList())
        assertEquals(listOf("op1"), completed.toList())

        queue.onOperationCompleted(true)
        assertEquals(listOf("op1", "op2"), completed.toList())
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun `timeout advances queue when GATT callback never arrives`() {
        val queue = BleGattOperationQueue(maxQueueSize = 10, operationTimeoutMs = 150L)
        val results = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val secondStarted = CountDownLatch(1)

        queue.enqueue("hungOp", BleGattOperationQueue.Priority.CONTROL, execute = { true }, onDone = {
            results.add("hungOp" to it)
        })
        queue.enqueue("nextOp", BleGattOperationQueue.Priority.CONTROL, execute = {
            secondStarted.countDown()
            true
        }, onDone = {
            results.add("nextOp" to it)
        })

        assertTrue("Second op should start after first times out", secondStarted.await(2, TimeUnit.SECONDS))
        queue.onOperationCompleted(true)

        assertEquals(listOf("hungOp" to false, "nextOp" to true), results.toList())
    }

    @Test
    fun `a pairing write can remain pending beyond the normal operation timeout`() {
        val queue = BleGattOperationQueue(operationTimeoutMs = 100L)
        val pairingCompleted = CountDownLatch(1)
        val defaultCompleted = CountDownLatch(1)
        val results = CopyOnWriteArrayList<Boolean>()
        try {
            queue.enqueue("pairingCccd", timeoutMs = 2_000L, execute = { true }, onDone = {
                results.add(it)
                pairingCompleted.countDown()
            })
            queue.enqueue("next", execute = { true }, onDone = {
                results.add(it)
                defaultCompleted.countDown()
            })
            assertTrue(!pairingCompleted.await(250, TimeUnit.MILLISECONDS))
            queue.onOperationCompleted(true)
            assertTrue(defaultCompleted.await(1, TimeUnit.SECONDS))
            assertEquals(listOf(true, false), results.toList())
        } finally {
            queue.clear()
        }
    }

    @Test
    fun `bounded queue sheds stale telemetry when full while accepting control ops`() {
        val queue = BleGattOperationQueue(maxQueueSize = 2, operationTimeoutMs = 5000L)
        val dropped = CopyOnWriteArrayList<String>()

        // Hold active op in-flight
        queue.enqueue("inflight", BleGattOperationQueue.Priority.CONTROL, execute = { true })
        // Fill 2 queued slots with telemetry
        assertTrue(queue.enqueue("tel1", BleGattOperationQueue.Priority.TELEMETRY, execute = { true }, onDone = {
            if (!it) dropped.add("tel1")
        }))
        assertTrue(queue.enqueue("tel2", BleGattOperationQueue.Priority.TELEMETRY, execute = { true }))
        // Control op should shed tel1 rather than failing
        assertTrue(queue.enqueue("ctrl", BleGattOperationQueue.Priority.CONTROL, execute = { true }))
        queue.clear()
    }

    @Test
    fun `atomic telemetry group is never torn mid-transfer and control ACKs preempt unstarted telemetry`() {
        val queue = BleGattOperationQueue(maxQueueSize = 6, operationTimeoutMs = 5000L)
        val executed = CopyOnWriteArrayList<String>()
        val shedOutcomes = CopyOnWriteArrayList<Boolean>()

        // Enqueue 3-fragment telemetry group 100 (frag1 starts immediately)
        assertTrue(queue.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.TELEMETRY,
            groupId = 100,
            operations = listOf(
                BleGattOperationQueue.GroupItem("g100-1", { executed.add("g100-1"); true }),
                BleGattOperationQueue.GroupItem("g100-2", { executed.add("g100-2"); true }),
                BleGattOperationQueue.GroupItem("g100-3", { executed.add("g100-3"); true })
            )
        ))

        // Enqueue unstarted 3-fragment telemetry group 101
        assertTrue(queue.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.TELEMETRY,
            groupId = 101,
            operations = listOf(
                BleGattOperationQueue.GroupItem("g101-1", { executed.add("g101-1"); true }, { shedOutcomes.add(it) }),
                BleGattOperationQueue.GroupItem("g101-2", { executed.add("g101-2"); true }, { shedOutcomes.add(it) }),
                BleGattOperationQueue.GroupItem("g101-3", { executed.add("g101-3"); true }, { shedOutcomes.add(it) })
            )
        ))

        // Enqueue 3-fragment telemetry group 102 (forces shedding of unstarted group 101 atomically, NOT started group 100!)
        assertTrue(queue.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.TELEMETRY,
            groupId = 102,
            operations = listOf(
                BleGattOperationQueue.GroupItem("g102-1", { executed.add("g102-1"); true }),
                BleGattOperationQueue.GroupItem("g102-2", { executed.add("g102-2"); true }),
                BleGattOperationQueue.GroupItem("g102-3", { executed.add("g102-3"); true })
            )
        ))

        // Enqueue CONTROL ACK ahead of unstarted telemetry group 102
        assertTrue(queue.enqueue("ack", BleGattOperationQueue.Priority.CONTROL, execute = {
            executed.add("ack")
            true
        }))

        // Complete all queued operations
        while (queue.pendingCount() > 0) {
            queue.onOperationCompleted(true)
        }

        // All fragments of started g100 completed first, then ACK ran BEFORE unstarted g102, and g101 was shed whole!
        assertEquals(
            listOf("g100-1", "g100-2", "g100-3", "ack", "g102-1", "g102-2", "g102-3"),
            executed.toList()
        )
        assertEquals(listOf(false, false, false), shedOutcomes.toList())
    }
}
