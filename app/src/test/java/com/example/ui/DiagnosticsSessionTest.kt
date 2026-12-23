package com.example.ui

import com.example.core.DiagnosticMode
import com.example.core.DiagnosticResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsSessionTest {
    @Test fun runsOnlyOnRequestAndDismissCancelsTheCurrentRunBeforeAReopen() = runTest {
        val started = mutableListOf<DiagnosticMode>()
        val closed = CompletableDeferred<Unit>()
        val session = DiagnosticsSession(this) { mode ->
            started += mode
            if (mode == DiagnosticMode.DIRECT) {
                try {
                    awaitCancellation()
                } finally {
                    closed.complete(Unit)
                }
            }
            DiagnosticResult.RouteChanged
        }
        runCurrent()
        assertTrue(started.isEmpty())
        val first = checkNotNull(session.run(DiagnosticMode.DIRECT))
        assertEquals(DiagnosticMode.DIRECT, session.state.value.running)
        assertNull(session.run(DiagnosticMode.VPN))
        runCurrent()
        assertEquals(listOf(DiagnosticMode.DIRECT), started)
        session.dismiss()
        assertEquals(DiagnosticsUiState(), session.state.value)

        checkNotNull(session.run(DiagnosticMode.VPN)).join()
        first.join()
        closed.await()
        assertEquals(listOf(DiagnosticMode.DIRECT, DiagnosticMode.VPN), started)
        assertEquals(DiagnosticsUiState(results = mapOf(DiagnosticMode.VPN to DiagnosticResult.RouteChanged)), session.state.value)
    }

    @Test fun cancellingClearsProgressAndTheNextRunReplacesThePreviousResult() = runTest {
        var runCount = 0
        val session = DiagnosticsSession(this) {
            if (++runCount == 1) awaitCancellation()
            DiagnosticResult.Measured(123L)
        }
        val first = checkNotNull(session.run(DiagnosticMode.DIRECT))
        runCurrent()
        session.cancel()
        first.join()
        assertTrue(first.isCancelled)
        assertNull(session.state.value.running)
        assertEquals(DiagnosticResult.Cancelled, session.state.value.results[DiagnosticMode.DIRECT])

        val retry = checkNotNull(session.run(DiagnosticMode.DIRECT))
        assertFalse(DiagnosticMode.DIRECT in session.state.value.results)
        retry.join()
        assertEquals(DiagnosticsUiState(results = mapOf(DiagnosticMode.DIRECT to DiagnosticResult.Measured(123L))), session.state.value)
    }
}
