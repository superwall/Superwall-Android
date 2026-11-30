package com.superwall.sdk.config

import com.superwall.sdk.misc.Either
import com.superwall.sdk.models.assignment.ConfirmableAssignment
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.ExperimentID
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.models.triggers.TriggerRule
import com.superwall.sdk.models.triggers.VariantOption
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.network.SuperwallAPI
import com.superwall.sdk.storage.LocalStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssignmentsTest {
    private var confirmed: Map<ExperimentID, Experiment.Variant> = emptyMap()
    private var unsent: Set<ExperimentID> = emptySet()

    private val storage =
        mockk<LocalStorage>(relaxed = true) {
            every { getConfirmedAssignments() } answers { confirmed }
            val confirmedSlot = slot<Map<ExperimentID, Experiment.Variant>>()
            every { saveConfirmedAssignments(capture(confirmedSlot)) } answers { confirmed = confirmedSlot.captured }
            every { getUnsentAssignments() } answers { unsent }
            val unsentSlot = slot<Set<ExperimentID>>()
            every { saveUnsentAssignments(capture(unsentSlot)) } answers { unsent = unsentSlot.captured }
        }
    private val network = mockk<SuperwallAPI>()

    private val variant = Experiment.Variant("a", Experiment.Variant.VariantType.TREATMENT, "pw_a")
    private val assignment = ConfirmableAssignment("exp", variant)

    @Test
    fun failedPostbackStaysUnsentAndIsPostedAgain() =
        runTest {
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            coEvery { network.confirmAssignments(any()) } returns Either.Failure(NetworkError.Unknown())
            val assignments = Assignments(storage, network, scope)

            assignments.confirmAssignment(assignment)
            scope.advanceUntilIdle()

            // The user keeps the variant, but the server never heard about it.
            assertEquals(variant, confirmed["exp"])
            assertTrue(assignments.isUnsent("exp"))

            coEvery { network.confirmAssignments(any()) } returns Either.Success(Unit)
            assignments.confirmAssignment(assignment)
            scope.advanceUntilIdle()

            coVerify(exactly = 2) { network.confirmAssignments(any()) }
            assertFalse(assignments.isUnsent("exp"))
        }

    @Test
    fun successfulPostbackIsSent() =
        runTest {
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            coEvery { network.confirmAssignments(any()) } returns Either.Success(Unit)
            val assignments = Assignments(storage, network, scope)

            assignments.confirmAssignment(assignment)
            scope.advanceUntilIdle()

            assertEquals(variant, confirmed["exp"])
            assertFalse(assignments.isUnsent("exp"))
        }

    @Test
    fun unconfirmedVariantIsKeptAcrossConfigRefreshes() {
        val options =
            listOf("a", "b").map { id ->
                VariantOption.stub().apply {
                    this.id = id
                    paywallId = "pw_$id"
                    percentage = 50
                    type = Experiment.Variant.VariantType.TREATMENT
                }
            }
        val triggers =
            setOf(
                Trigger.stub().apply {
                    rules =
                        listOf(
                            TriggerRule.stub().apply {
                                experimentId = "exp"
                                experimentGroupId = "group"
                                variants = options
                            },
                        )
                },
            )
        val assignments = Assignments(storage, network, TestScope())

        assignments.choosePaywallVariants(triggers)
        val first = assignments.unconfirmedAssignments["exp"]
        // With 50/50 variants this re-rolled about half the time.
        repeat(100) {
            assignments.choosePaywallVariants(triggers)
            assertEquals(first, assignments.unconfirmedAssignments["exp"])
        }
    }
}
