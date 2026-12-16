package com.prompt.multiblecommunication

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GattOperationQueueTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun operationsExecuteStrictlyInFifoOrder() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L)
        val executed = mutableListOf<String>()

        queue.enqueue("op1") {
            executed.add("op1")
            true
        }
        queue.enqueue("op2") {
            executed.add("op2")
            true
        }
        queue.enqueue("op3") {
            executed.add("op3")
            true
        }

        // Only op1 should have started until its callback fires
        assertEquals(listOf("op1"), executed)
        assertEquals(3, queue.pendingCount)

        queue.onOperationCompleted()
        assertEquals(listOf("op1", "op2"), executed)
        assertEquals(2, queue.pendingCount)

        queue.onOperationCompleted()
        assertEquals(listOf("op1", "op2", "op3"), executed)
        assertEquals(1, queue.pendingCount)

        queue.onOperationCompleted()
        assertEquals(0, queue.pendingCount)
    }

    @Test
    fun synchronousCallbackInsideExecuteAdvancesCleanly() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L)
        val executed = mutableListOf<String>()

        queue.enqueue("syncOp") {
            executed.add("syncOp")
            queue.onOperationCompleted()
            true
        }
        queue.enqueue("nextOp") {
            executed.add("nextOp")
            true
        }

        assertEquals(listOf("syncOp", "nextOp"), executed)
        assertEquals(1, queue.pendingCount)
    }

    @Test
    fun failedOperationInvokesCallbackAndContinuesQueue() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L)
        val events = mutableListOf<String>()

        queue.enqueue(
            name = "failingOp",
            onTimeoutOrFailure = { events.add("failed") }
        ) {
            events.add("try-fail")
            false
        }
        queue.enqueue("recoveryOp") {
            events.add("recovered")
            true
        }

        assertEquals(listOf("try-fail", "failed", "recovered"), events)
        assertEquals(1, queue.pendingCount)
    }

    @Test
    fun throwingOperationDoesNotStallQueue() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L)
        val events = mutableListOf<String>()

        queue.enqueue(
            name = "throwingOp",
            onTimeoutOrFailure = { events.add("handled") }
        ) {
            throw IllegalStateException("Simulated BLE stack failure")
        }
        queue.enqueue("afterThrow") {
            events.add("afterThrow")
            true
        }

        assertEquals(listOf("handled", "afterThrow"), events)
    }

    @Test
    fun timeoutWatchdogAdvancesStalledOperation() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 100L)
        val latch = CountDownLatch(2)
        val events = Collections.synchronizedList(mutableListOf<String>())

        queue.enqueue(
            name = "stalledOp",
            onTimeoutOrFailure = {
                events.add("timedOut")
                latch.countDown()
            }
        ) {
            events.add("startedStalled")
            true // never calls onOperationCompleted
        }
        queue.enqueue("afterTimeout") {
            events.add("afterTimeout")
            latch.countDown()
            true
        }

        assertTrue("Queue did not recover from timeout in time", latch.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("startedStalled", "timedOut", "afterTimeout"), events)
    }

    @Test
    fun clearDropsPendingOperationsAndRejectsNewOnes() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L)
        val executed = mutableListOf<String>()

        queue.enqueue("op1") {
            executed.add("op1")
            true
        }
        queue.enqueue("op2") {
            executed.add("op2")
            true
        }

        queue.clear()
        assertEquals(0, queue.pendingCount)
        assertFalse(queue.enqueue("op3") {
            executed.add("op3")
            true
        })

        // Late callback after clear should be a safe no-op
        queue.onOperationCompleted()
        assertEquals(listOf("op1"), executed)
    }

    @Test
    fun maxQueueSizeCapsPendingOperations() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L, maxQueueSize = 2)
        assertTrue(queue.enqueue("active") { true })
        assertTrue(queue.enqueue("queued1") { true })
        assertTrue(queue.enqueue("queued2") { true })
        assertFalse(queue.enqueue("overflow") { true })
    }

    @Test
    fun chunkPayloadSplitsAccordingToMtu() {
        val payload = "^F20{1:1,2400,N,8,1,9,76,84,1,0,0,0,0 ;2:2,2400,N,8,1,31,40,84,3,0,0,0,0 ;}$".toByteArray()

        // Default MTU 23 -> 20-byte chunks
        val defaultChunks = GattOperationQueue.chunkPayload(payload, 23)
        assertTrue(defaultChunks.size > 1)
        assertTrue(defaultChunks.all { it.size <= 20 })
        val reassembledDefault = defaultChunks.reduce { acc, bytes -> acc + bytes }
        assertArrayEquals(payload, reassembledDefault)

        // Large MTU 512 -> single packet
        val largeChunks = GattOperationQueue.chunkPayload(payload, 512)
        assertEquals(1, largeChunks.size)
        assertArrayEquals(payload, largeChunks[0])

        // Custom MTU 53 -> 50-byte chunks
        val mediumChunks = GattOperationQueue.chunkPayload(payload, 53)
        assertEquals(2, mediumChunks.size)
        assertEquals(50, mediumChunks[0].size)
        assertEquals(payload.size - 50, mediumChunks[1].size)
        assertArrayEquals(payload, mediumChunks[0] + mediumChunks[1])
    }

    @Test
    fun mismatchedCallbackPrefixDoesNotCompleteActiveOperation() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 2_000L)
        val executed = mutableListOf<String>()

        queue.enqueue("enableNotifications(ff01)") {
            executed.add("enableNotifications")
            true
        }
        queue.enqueue("writeCharacteristic(1/1)") {
            executed.add("write")
            true
        }

        // Simulate late onMtuChanged arriving while enableNotifications is active
        queue.onOperationCompleted("requestMtu")
        assertEquals(listOf("enableNotifications"), executed)
        assertEquals(2, queue.pendingCount)

        // Matching callback completes enableNotifications and advances to write
        queue.onOperationCompleted("enableNotifications")
        assertEquals(listOf("enableNotifications", "write"), executed)
        assertEquals(1, queue.pendingCount)
    }

    @Test
    fun perOperationTimeoutOverridesQueueDefault() {
        val queue = GattOperationQueue("BLE1", scope, operationTimeoutMs = 5_000L)
        val latch = CountDownLatch(1)

        queue.enqueue(
            name = "requestMtu(512)",
            timeoutMs = 80L,
            onTimeoutOrFailure = { latch.countDown() }
        ) {
            true
        }

        assertTrue("Per-operation timeout did not trigger promptly", latch.await(1, TimeUnit.SECONDS))
    }
}
