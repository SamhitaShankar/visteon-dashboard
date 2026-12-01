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
}
