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

class Assignments(
    private val storage: LocalStorage,
    private val network: SuperwallAPI,
    private val ioScope: CoroutineScope,
    unconfirmedAssignments: Map<ExperimentID, Experiment.Variant> = emptyMap(),
) {
    private data class State(
        val confirmed: Map<ExperimentID, Experiment.Variant>,
        // Assignments that are yet to be confirmed, saved so that the next launch keeps them.
        val unconfirmed: Map<ExperimentID, Experiment.Variant>,
        // Bumped by reset(): an answer from the server that comes after it is the previous user's.
        val generation: Int = 0,
        // The variants whose confirmation is in flight: another presentation of the same one
        // meanwhile doesn't post again. Kept per variant, as a config fetch can replace an
        // experiment's variant while its confirmation is out, and the new one needs its own.
        val confirming: Set<Pair<ExperimentID, String>> = emptySet(),
    )

    // The assignments, and every change to them, wherever it comes from (config fetches, resets,
    // the server's answers on IO coroutines), is one atomic update of this state.
    private val state =
        MutableStateFlow(
            State(
                confirmed = storage.getConfirmedAssignments(),
                unconfirmed = storage.getUnconfirmedAssignments() + unconfirmedAssignments,
            ),
        )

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

    /**
     * Posts the assignment to the server, and counts it confirmed only once the server has it.
     * Until then it stays unconfirmed, so the next presentation posts it again.
     */
    fun confirmAssignment(assignment: ConfirmableAssignment) {
        withErrorTracking {
            val experimentId = assignment.experimentId
            val inFlight = experimentId to assignment.variant.id
            val before =
                state.getAndUpdate {
                    if (inFlight in it.confirming) it else it.copy(confirming = it.confirming + inFlight)
                }
            if (inFlight in before.confirming) return@withErrorTracking
            val generation = before.generation

            val postback: AssignmentPostback = AssignmentPostback.create(assignment)
            ioScope.launch {
                val result =
                    try {
                        network.confirmAssignments(postback)
                    } finally {
                        state.update {
                            if (it.generation == generation) it.copy(confirming = it.confirming - inFlight) else it
                        }
                    }
                result.then {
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

    /** [onlyFor]: the generation an answer from the server is for; it is dropped once a reset came since. */
    private fun updateAssignments(
        onlyFor: Int? = null,
        operation: (
            confirmed: Map<ExperimentID, Experiment.Variant>,
            unconfirmed: Map<ExperimentID, Experiment.Variant>,
        ) -> ConfigLogic.AssignmentOutcome,
    ) {
        withErrorTracking {
            state.update { current ->
                if (onlyFor != null && onlyFor != current.generation) {
                    current
                } else {
                    val outcome = operation(current.confirmed, current.unconfirmed)
                    current.copy(confirmed = outcome.confirmed.toMap(), unconfirmed = outcome.unconfirmed.toMap())
                }
            }
            persist()
        }
    }

    fun reset() {
        state.update { State(confirmed = emptyMap(), unconfirmed = emptyMap(), generation = it.generation + 1) }
        persist()
    }

    /**
     * Saves the latest state. Saves from two threads can land out of order, so each one checks
     * afterwards that what it saved is still the latest, and saves again if not: the last save is
     * always of the latest state.
     */
    private fun persist() {
        while (true) {
            val saved = state.value
            storage.saveConfirmedAssignments(saved.confirmed)
            storage.saveUnconfirmedAssignments(saved.unconfirmed)
            val now = state.value
            if (now.confirmed == saved.confirmed && now.unconfirmed == saved.unconfirmed) return
        }
    }
}
