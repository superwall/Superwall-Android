package com.superwall.sdk.config

import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.then
import com.superwall.sdk.models.assignment.Assignment
import com.superwall.sdk.models.assignment.AssignmentPostback
import com.superwall.sdk.models.assignment.ConfirmableAssignment
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.ExperimentID
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.network.SuperwallAPI
import com.superwall.sdk.storage.LocalStorage
import com.superwall.sdk.utilities.withErrorTracking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class Assignments(
    private val storage: LocalStorage,
    private val network: SuperwallAPI,
    private val ioScope: CoroutineScope,
    unconfirmedAssignments: Map<ExperimentID, Experiment.Variant> = emptyMap(),
) {
    private data class State(
        // Assignments that are yet to be confirmed, saved so that the next launch keeps them.
        val unconfirmed: Map<ExperimentID, Experiment.Variant>,
        // Bumped by reset(): an answer from the server that comes after it is the previous user's.
        val generation: Int = 0,
        // Experiments whose confirmation is in flight: another presentation meanwhile doesn't post again.
        val confirming: Set<ExperimentID> = emptySet(),
    )

    // Every change is an atomic update of this state, wherever it comes from: config fetches,
    // resets, and the server's answers on IO coroutines.
    private val state = MutableStateFlow(State(storage.getUnconfirmedAssignments() + unconfirmedAssignments))

    // The server's answers apply one at a time.
    private val answers = Mutex()

    val unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>
        get() = state.value.unconfirmed

    fun choosePaywallVariants(triggers: Set<Trigger>) {
        updateAssignments { confirmed, unconfirmed ->
            ConfigLogic.chooseAssignments(
                fromTriggers = triggers,
                confirmedAssignments = confirmed,
                unconfirmedAssignments = unconfirmed,
            )
        }
    }

    suspend fun getAssignments(triggers: Set<Trigger>): Either<List<Assignment>, NetworkError> {
        val generation = state.value.generation
        return network
            .getAssignments()
            .then {
                answers.withLock {
                    updateAssignments(onlyFor = generation) { confirmed, unconfirmed ->
                        ConfigLogic.transferAssignmentsFromServerToDisk(
                            assignments = it,
                            triggers = triggers,
                            confirmedAssignments = confirmed,
                            unconfirmedAssignments = unconfirmed,
                        )
                    }
                }
            }
    }

    /**
     * Posts the assignment to the server, and counts it confirmed only once the server has it.
     * Until then it stays unconfirmed, so the next presentation posts it again.
     */
    fun confirmAssignment(assignment: ConfirmableAssignment) {
        withErrorTracking {
            val experimentId = assignment.experimentId
            val before =
                state.getAndUpdate {
                    if (experimentId in it.confirming) it else it.copy(confirming = it.confirming + experimentId)
                }
            if (experimentId in before.confirming) return@withErrorTracking
            val generation = before.generation

            val postback: AssignmentPostback = AssignmentPostback.create(assignment)
            ioScope.launch {
                val result =
                    try {
                        network.confirmAssignments(postback)
                    } finally {
                        state.update {
                            if (it.generation == generation) it.copy(confirming = it.confirming - experimentId) else it
                        }
                    }
                result.then {
                    answers.withLock {
                        updateAssignments(onlyFor = generation) { confirmed, unconfirmed ->
                            val held = unconfirmed[experimentId]
                            // Only the variant the user still holds, as they hold it now: a config
                            // fetch may have replaced it, or changed its paywall.
                            if (held?.id == assignment.variant.id) {
                                ConfigLogic.move(ConfirmableAssignment(experimentId, held), unconfirmed, confirmed)
                            } else {
                                ConfigLogic.AssignmentOutcome(confirmed, unconfirmed)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Applies [operation] to the confirmed and unconfirmed assignments. It commits only against the
     * state it read, and runs again if something changed it meanwhile. [onlyFor]: the generation
     * the update is for; it is dropped once a reset came since.
     */
    private fun updateAssignments(
        onlyFor: Int? = null,
        operation: (
            confirmed: Map<ExperimentID, Experiment.Variant>,
            unconfirmed: Map<ExperimentID, Experiment.Variant>,
        ) -> ConfigLogic.AssignmentOutcome,
    ) {
        withErrorTracking {
            while (true) {
                val current = state.value
                if (onlyFor != null && onlyFor != current.generation) return@withErrorTracking
                val before = storage.getConfirmedAssignments()
                val outcome = operation(before, current.unconfirmed)
                if (state.compareAndSet(current, current.copy(unconfirmed = outcome.unconfirmed.toMap()))) {
                    storage.saveConfirmedAssignments(outcome.confirmed.toMap())
                    storage.saveUnconfirmedAssignments(outcome.unconfirmed.toMap())
                    undoIfResetDuringSave(current.generation, before, outcome)
                    return@withErrorTracking
                }
            }
        }
    }

    /**
     * A reset between the commit and the saves above may have cleared storage before they landed,
     * putting the previous user's assignments back. Take back what this update saved.
     */
    private fun undoIfResetDuringSave(
        generation: Int,
        before: Map<ExperimentID, Experiment.Variant>,
        outcome: ConfigLogic.AssignmentOutcome,
    ) {
        val now = state.value
        if (now.generation == generation) return
        storage.saveUnconfirmedAssignments(now.unconfirmed)
        val saved = outcome.confirmed.filter { (id, variant) -> before[id] != variant }
        storage.saveConfirmedAssignments(storage.getConfirmedAssignments().filterNot { (id, variant) -> saved[id] == variant })
    }

    fun reset() {
        state.update { State(unconfirmed = emptyMap(), generation = it.generation + 1) }
        storage.saveUnconfirmedAssignments(emptyMap())
    }
}
