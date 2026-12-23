package com.example.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TunTeardownTest {
    @Test
    fun boundedServiceWaitNeverClosesTheDescriptorBeforeNativeStop() = runTest {
        val order = mutableListOf<String>()
        val nativeStopped = CompletableDeferred<Unit>()
        val fdClosed = closeTunAfterNativeStop(this, nativeStopped) { order += "close FD" }
        val serviceWait = async { awaitNativeStop(fdClosed) }
        runCurrent()
        assertFalse(serviceWait.isCompleted)
        advanceTimeBy(3_000)
        runCurrent()
        assertFalse(serviceWait.await())
        assertFalse(fdClosed.isCompleted)
        assertTrue(order.isEmpty())

        order += "native stop acknowledged"
        nativeStopped.complete(Unit)
        fdClosed.await()
        assertEquals(listOf("native stop acknowledged", "close FD"), order)
        assertTrue(awaitNativeStop(fdClosed))
    }
}
