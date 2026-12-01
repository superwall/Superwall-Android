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
import kotlinx.coroutines.launch

class Assignments(
    private val storage: LocalStorage,
    private val network: SuperwallAPI,
    private val ioScope: CoroutineScope,
    unconfirmedAssignments: Map<ExperimentID, Experiment.Variant> = emptyMap(),
) {
    // Every read-modify-write of the assignments, and reset(), runs under this lock: confirmations
    // answer on an IO coroutine while config fetches and resets update them on other threads.
    private val lock = Any()

    // Assignments that are yet to be confirmed, saved so that the next launch keeps them.
    @Volatile
    private var _unconfirmedAssignments: Map<ExperimentID, Experiment.Variant> =
        storage.getUnconfirmedAssignments() + unconfirmedAssignments
    val unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>
        get() = _unconfirmedAssignments

    // Bumped by reset(): a confirmation answering after it belongs to the previous user.
    private var userGeneration = 0

    // Experiments whose confirmation is in flight: another presentation meanwhile doesn't post again.
    private val postbacksInFlight = mutableSetOf<ExperimentID>()

    fun choosePaywallVariants(triggers: Set<Trigger>) {
        updateAssignments { confirmedAssignments ->
            ConfigLogic.chooseAssignments(
                fromTriggers = triggers,
                confirmedAssignments = confirmedAssignments,
                unconfirmedAssignments = unconfirmedAssignments,
            )
        }
    }

    suspend fun getAssignments(triggers: Set<Trigger>): Either<List<Assignment>, NetworkError> {
        val user = synchronized(lock) { userGeneration }
        return network
            .getAssignments()
            .then {
                // The server's assignments for a user reset since are not the current user's.
                updateAssignments(onlyFor = user) { confirmedAssignments ->
                    ConfigLogic.transferAssignmentsFromServerToDisk(
                        assignments = it,
                        triggers = triggers,
                        confirmedAssignments = confirmedAssignments,
                        unconfirmedAssignments = unconfirmedAssignments,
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
            val user =
                synchronized(lock) {
                    if (!postbacksInFlight.add(assignment.experimentId)) return@withErrorTracking
                    userGeneration
                }
            val postback: AssignmentPostback = AssignmentPostback.create(assignment)
            ioScope.launch {
                val result =
                    try {
                        network.confirmAssignments(postback)
                    } finally {
                        synchronized(lock) {
                            if (userGeneration == user) postbacksInFlight.remove(assignment.experimentId)
                        }
                    }
                result.then {
                    updateAssignments(onlyFor = user) { confirmedAssignments ->
                        val unconfirmed = unconfirmedAssignments[assignment.experimentId]
                        // Only the variant the user still holds: a config fetch may have replaced it.
                        if (unconfirmed?.id == assignment.variant.id) {
                            // As the user holds it now: a config fetch may have changed its paywall.
                            ConfigLogic.move(
                                ConfirmableAssignment(assignment.experimentId, unconfirmed),
                                unconfirmedAssignments,
                                confirmedAssignments,
                            )
                        } else {
                            ConfigLogic.AssignmentOutcome(confirmedAssignments, unconfirmedAssignments)
                        }
                    }
                }
            }
        }
    }

    /** [onlyFor]: the user generation the update is for; it is dropped if a reset came since. */
    private fun updateAssignments(
        onlyFor: Int? = null,
        operation: (Map<ExperimentID, Experiment.Variant>) -> ConfigLogic.AssignmentOutcome,
    ) {
        withErrorTracking {
            synchronized(lock) {
                // An answer that comes after reset() concerns the previous user only.
                if (onlyFor != null && onlyFor != userGeneration) return@withErrorTracking

                val updatedAssignments = operation(storage.getConfirmedAssignments())
                _unconfirmedAssignments = updatedAssignments.unconfirmed.toMap()

                storage.saveConfirmedAssignments(updatedAssignments.confirmed.toMap())
                storage.saveUnconfirmedAssignments(_unconfirmedAssignments)
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            userGeneration++
            postbacksInFlight.clear()
            _unconfirmedAssignments = emptyMap()
            storage.saveUnconfirmedAssignments(emptyMap())
        }
    }
}
