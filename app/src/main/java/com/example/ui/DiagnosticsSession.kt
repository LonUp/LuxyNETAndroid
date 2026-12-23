package com.example.ui

import com.example.core.DiagnosticMode
import com.example.core.DiagnosticResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal data class DiagnosticsUiState(
    val running: DiagnosticMode? = null,
    val results: Map<DiagnosticMode, DiagnosticResult> = emptyMap()
)

/** Callbacks run on the UI dispatcher. Only the current job can publish a result. */
internal class DiagnosticsSession(
    private val scope: CoroutineScope,
    private val runCheck: suspend (DiagnosticMode) -> DiagnosticResult
) {
    private val _state = MutableStateFlow(DiagnosticsUiState())
    val state = _state.asStateFlow()
    private var running: Job? = null

    fun run(mode: DiagnosticMode): Job? {
        if (running != null) return null
        _state.value = _state.value.copy(running = mode, results = _state.value.results - mode)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = runCheck(mode)
                if (running === coroutineContext.job) {
                    _state.value = DiagnosticsUiState(results = _state.value.results + (mode to result))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (running === coroutineContext.job) {
                    _state.value = DiagnosticsUiState(results = _state.value.results + (mode to DiagnosticResult.Unreachable))
                }
            } finally {
                if (running === coroutineContext.job) running = null
            }
        }
        running = job
        job.start()
        return job
    }

    fun cancel() {
        val mode = _state.value.running ?: return
        stop()
        _state.value = DiagnosticsUiState(results = _state.value.results + (mode to DiagnosticResult.Cancelled))
    }

    fun dismiss() {
        stop()
        _state.value = DiagnosticsUiState()
    }

    private fun stop() {
        val previous = running
        running = null
        previous?.cancel()
    }
}
