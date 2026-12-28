package me.rerere.rikkahub.ui.pages.setting.doctor

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DoctorViewModel(
    private val app: Context,
    private val checks: DoctorChecks,
) : ViewModel() {

    data class State(
        val results: List<DoctorCheck> = emptyList(),
        val running: Boolean = false,
        val lastRunAtMs: Long? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init { runAll() }

    fun runAll() {
        if (_state.value.running) return
        viewModelScope.launch {
            _state.value = _state.value.copy(running = true)
            val results = try {
                checks.runAll()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                listOf(checks.errorRow(t))
            }
            _state.value = State(
                results = results,
                running = false,
                lastRunAtMs = System.currentTimeMillis(),
            )
        }
    }

    suspend fun applyAutoFix(fix: FixAction.AutoFix): AutoFixResult {
        val result = try {
            fix.run()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AutoFixResult(ok = false, message = "${t::class.simpleName}: ${t.message.orEmpty()}")
        }
        // Re-run all checks so the fix's effect (including any pending-rebuild state) shows up.
        runAll()
        return result
    }

    /** Plain-text dump suitable for copying to a support chat. Shared formatter. */
    fun buildReport(): String = DoctorReport.format(app, _state.value.results)
}
