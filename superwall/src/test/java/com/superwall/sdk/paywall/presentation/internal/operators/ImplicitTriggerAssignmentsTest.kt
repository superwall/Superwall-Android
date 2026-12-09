package com.superwall.sdk.paywall.presentation.internal.operators

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.config.Assignments
import com.superwall.sdk.models.assignment.ConfirmableAssignment
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.InternalTriggerResult
import com.superwall.sdk.paywall.presentation.internal.PresentationRequest
import com.superwall.sdk.paywall.presentation.internal.PresentationRequestType
import com.superwall.sdk.paywall.presentation.internal.request.PresentationInfo
import com.superwall.sdk.paywall.presentation.rule_logic.RuleEvaluationOutcome
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test

/**
 * An implicit placement that replaces a paywall (handleImplicitTrigger on iOS) confirms holdout
 * and paywall assignments; the paywall-decline check doesn't.
 */
class ImplicitTriggerAssignmentsTest {
    private val assignment =
        ConfirmableAssignment(
            experimentId = "exp",
            variant = Experiment.Variant(id = "v", type = Experiment.Variant.VariantType.HOLDOUT, paywallId = null),
        )

    private fun request(type: PresentationRequestType) =
        PresentationRequest(
            presentationInfo = PresentationInfo.ImplicitTrigger(EventData.stub()),
            flags =
                PresentationRequest.Flags(
                    isDebuggerLaunched = false,
                    entitlements = MutableStateFlow<SubscriptionStatus?>(SubscriptionStatus.Inactive),
                    isPaywallPresented = true,
                    type = type,
                ),
        )

    private val holdoutOutcome =
        RuleEvaluationOutcome(
            confirmableAssignment = assignment,
            triggerResult = InternalTriggerResult.Holdout(Experiment.presentById("exp")),
        )

    @Test
    fun `handleImplicitTrigger confirms holdout and paywall assignments`() =
        Given("a handleImplicitTrigger request") {
            val assignments = mockk<Assignments>(relaxed = true)
            val request = request(PresentationRequestType.HandleImplicitTrigger)

            When("the holdout and paywall assignments are confirmed") {
                confirmHoldoutAssignment(request, assignments, holdoutOutcome)
                confirmPaywallAssignment(assignment, request, isDebuggerLaunched = false, assignments = assignments)
            }

            Then("both are confirmed, as on iOS") {
                verify(exactly = 2) { assignments.confirmAssignment(assignment) }
            }
        }

    @Test
    fun `paywall decline check confirms nothing`() =
        Given("a paywall decline check") {
            val assignments = mockk<Assignments>(relaxed = true)
            val request = request(PresentationRequestType.GetImplicitPresentationResult)

            When("the holdout and paywall assignments are confirmed") {
                confirmHoldoutAssignment(request, assignments, holdoutOutcome)
                confirmPaywallAssignment(assignment, request, isDebuggerLaunched = false, assignments = assignments)
            }

            Then("neither is confirmed") {
                verify(exactly = 0) { assignments.confirmAssignment(any()) }
            }
        }
}
