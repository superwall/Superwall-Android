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
    private val lock = Any()

    // Raised on reset, so postbacks made for the previous user are ignored.
    private var generation = 0

    // A memory store of assignments that are yet to be confirmed. Kept while their
    // variant is still in the experiment, so a config refresh doesn't re-roll them.
    private var _unconfirmedAssignments = unconfirmedAssignments.toMutableMap()
    val unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>
        get() = _unconfirmedAssignments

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
        val requestedFor = currentGeneration()
        return network
            .getAssignments()
            .then {
                synchronized(lock) {
                    updateAssignments { confirmedAssignments ->
                        ConfigLogic.transferAssignmentsFromServerToDisk(
                            assignments = it,
                            triggers = triggers,
                            confirmedAssignments = confirmedAssignments,
                            unconfirmedAssignments = unconfirmedAssignments,
                        )
                    }
                    // The server already has these, but only where its variant is the
                    // one confirmed here. One it sent for a variant no longer in the
                    // experiment wasn't taken, so a replacement confirmed here stays unsent.
                    val confirmed = storage.getConfirmedAssignments()
                    it
                        .filter { assignment -> confirmed[assignment.experimentId]?.id == assignment.variantId }
                        .forEach { assignment -> markSent(assignment.experimentId, confirmed.getValue(assignment.experimentId), requestedFor) }
                }
            }
    }

    /**
     * Whether the experiment's confirmed assignment still has to be posted to the
     * server, because the last postback failed or hasn't finished.
     */
    fun isUnsent(experimentId: ExperimentID): Boolean =
        withErrorTracking { experimentId in storage.getUnsentAssignments() }.getSuccess() ?: false

    /**
     * Confirms the assignment on the device straight away, so the user keeps the
     * variant, and posts it to the server. Until the server accepts it, the
     * assignment stays unsent and is posted again the next time its placement is
     * presented, as on iOS.
     */
    fun confirmAssignment(assignment: ConfirmableAssignment) {
        withErrorTracking {
            val postback: AssignmentPostback = AssignmentPostback.create(assignment)

            updateAssignments { confirmedAssignments ->
                ConfigLogic.move(
                    assignment,
                    unconfirmedAssignments,
                    confirmedAssignments,
                )
            }
            val postedFor =
                synchronized(lock) {
                    storage.saveUnsentAssignments(storage.getUnsentAssignments() + assignment.experimentId)
                    generation
                }

            ioScope.launch {
                if (network.confirmAssignments(postback) is Either.Success) {
                    markSent(assignment.experimentId, assignment.variant, postedFor)
                }
            }
        }
    }

    private fun currentGeneration(): Int = synchronized(lock) { generation }

    /**
     * Marks the experiment's assignment sent, if the user hasn't changed since
     * [postedFor] and [variant] is still the one confirmed: a postback that
     * finishes after a reset or a newer confirmation mustn't clear their marker.
     */
    private fun markSent(
        experimentId: ExperimentID,
        variant: Experiment.Variant,
        postedFor: Int,
    ) {
        withErrorTracking {
            synchronized(lock) {
                if (postedFor != generation || storage.getConfirmedAssignments()[experimentId] != variant) {
                    return@synchronized
                }
                val unsent = storage.getUnsentAssignments()
                if (experimentId in unsent) {
                    storage.saveUnsentAssignments(unsent - experimentId)
                }
            }
        }
    }

    private fun updateAssignments(operation: (Map<ExperimentID, Experiment.Variant>) -> ConfigLogic.AssignmentOutcome) {
        withErrorTracking {
            synchronized(lock) {
                val confirmedAssignments = storage.getConfirmedAssignments()

                val updatedAssignments = operation(confirmedAssignments)
                _unconfirmedAssignments = updatedAssignments.unconfirmed.toMutableMap()

                storage.saveConfirmedAssignments(updatedAssignments.confirmed.toMutableMap())
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            generation++
            _unconfirmedAssignments.clear()
        }
    }
}
