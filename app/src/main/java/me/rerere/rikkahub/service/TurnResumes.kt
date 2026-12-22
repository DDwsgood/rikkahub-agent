package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Outcomes of the generations an approval started within one turn.
 *
 * A turn's [SendMessageTurn.result] completes when the first generation pauses for approval.
 * Every later generation runs in its own job and reports here, so the caller that started the
 * turn can still read the outcome after that job is gone.
 */
internal class TurnResumes {
    /** [failure] belongs to the latest resume: a later successful one supersedes an earlier error. */
    data class State(val finished: Int = 0, val failure: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun recordFinished(failure: String?) = _state.update { State(it.finished + 1, failure) }
}
