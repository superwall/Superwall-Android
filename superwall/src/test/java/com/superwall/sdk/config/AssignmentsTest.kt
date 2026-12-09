package com.superwall.sdk.config

import com.superwall.sdk.And
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.misc.Either
import com.superwall.sdk.models.assignment.Assignment
import com.superwall.sdk.models.assignment.AssignmentPostback
import com.superwall.sdk.models.assignment.ConfirmableAssignment
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.ExperimentID
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.models.triggers.TriggerPreloadBehavior
import com.superwall.sdk.models.triggers.TriggerRule
import com.superwall.sdk.models.triggers.VariantOption
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.network.SuperwallAPI
import com.superwall.sdk.storage.LocalStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssignmentsTest {
    // What LocalStorage keeps on disk, surviving a new Assignments (a restart).
    private val confirmedOnDisk = mutableMapOf<ExperimentID, Experiment.Variant>()
    private val unconfirmedOnDisk = mutableMapOf<ExperimentID, Experiment.Variant>()

    // Runs once, just before the next save of confirmed assignments lands.
    private var beforeNextConfirmedSave: (() -> Unit)? = null

    private val storage =
        mockk<LocalStorage>(relaxed = true) {
            every { getConfirmedAssignments() } answers { confirmedOnDisk.toMap() }
            every { saveConfirmedAssignments(any()) } answers {
                beforeNextConfirmedSave?.also { beforeNextConfirmedSave = null }?.invoke()
                confirmedOnDisk.clear()
                confirmedOnDisk.putAll(firstArg())
            }
            every { getUnconfirmedAssignments() } answers { unconfirmedOnDisk.toMap() }
            every { saveUnconfirmedAssignments(any()) } answers {
                unconfirmedOnDisk.clear()
                unconfirmedOnDisk.putAll(firstArg())
            }
        }

    private val postbacks = mutableListOf<CompletableDeferred<Either<Unit, NetworkError>>>()
    private val network =
        mockk<SuperwallAPI> {
            coEvery { confirmAssignments(any<AssignmentPostback>()) } coAnswers {
                CompletableDeferred<Either<Unit, NetworkError>>().also { postbacks += it }.await()
            }
        }

    /** One experiment with only variant B. */
    private fun triggersWithout(variantId: String): Set<Trigger> = triggers("B", variantIds = listOf("A", "B") - variantId)

    /** One experiment whose weight is all on [variantId], so the roll is known. */
    private fun triggers(
        variantId: String,
        paywallOfA: String = "paywall-A",
        variantIds: List<String> = listOf("A", "B"),
    ): Set<Trigger> =
        setOf(
            Trigger(
                "placement",
                listOf(
                    TriggerRule(
                        experimentId = "exp",
                        experimentGroupId = "group",
                        variants =
                            variantIds.map { id ->
                                VariantOption(
                                    Experiment.Variant.VariantType.TREATMENT,
                                    id,
                                    if (id == variantId) 100 else 0,
                                    if (id == "A") paywallOfA else "paywall-$id",
                                )
                            },
                        expressionCEL = null,
                        preload = TriggerRule.TriggerPreload(TriggerPreloadBehavior.ALWAYS),
                    ),
                ),
            ),
        )

    private fun TestScope.assignments() = Assignments(storage, network, backgroundScope)

    private fun Assignments.present() {
        val variant = confirmedOnDisk["exp"] ?: unconfirmedAssignments.getValue("exp")
        if (variant !in confirmedOnDisk.values) confirmAssignment(ConfirmableAssignment("exp", variant))
    }

    @Test
    fun `an assignment is confirmed only once its postback succeeds, and a failed one is posted again`() =
        runTest {
            Given("an assignment the user is shown while the server can't be reached") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()

                Then("it is not confirmed while the postback waits") {
                    assertNull(confirmedOnDisk["exp"])
                }

                When("the postback fails") {
                    postbacks.removeAt(0).complete(Either.Failure(NetworkError.Unknown()))
                    runCurrent()

                    Then("the assignment is still unconfirmed") {
                        assertNull(confirmedOnDisk["exp"])
                        assertEquals("A", assignments.unconfirmedAssignments["exp"]?.id)
                    }
                }

                When("the user is shown it again and the postback succeeds") {
                    assignments.present()
                    runCurrent()
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    runCurrent()

                    Then("it was posted again, and is now confirmed") {
                        coVerify(exactly = 2) { network.confirmAssignments(any()) }
                        assertEquals("A", confirmedOnDisk["exp"]?.id)
                        assertNull(assignments.unconfirmedAssignments["exp"])
                    }
                }
            }
        }

    @Test
    fun `a confirmation that answers after reset is not given to the new user`() =
        runTest {
            Given("a postback in flight when the user is reset") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()
                confirmedOnDisk.clear() // LocalStorage.reset
                assignments.reset()
                assignments.choosePaywallVariants(triggers("B"))

                When("the previous user's postback succeeds") {
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    runCurrent()

                    Then("the new user's assignment stays theirs, unconfirmed") {
                        assertNull(confirmedOnDisk["exp"])
                        assertEquals("B", assignments.unconfirmedAssignments["exp"]?.id)
                    }
                }
            }
        }

    @Test
    fun `a presentation while a confirmation is in flight does not post again`() =
        runTest {
            Given("a postback in flight") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()

                When("the paywall is shown twice more") {
                    assignments.present()
                    assignments.present()
                    runCurrent()

                    Then("only one confirmation was sent") {
                        coVerify(exactly = 1) { network.confirmAssignments(any()) }
                    }
                }
            }
        }

    @Test
    fun `a confirmation for a variant the user no longer holds confirms nothing`() =
        runTest {
            Given("a postback for A in flight when a new config drops A") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()
                assignments.choosePaywallVariants(triggersWithout("A"))

                When("the postback for A succeeds") {
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    runCurrent()

                    Then("the user keeps B, unconfirmed") {
                        assertNull(confirmedOnDisk["exp"])
                        assertEquals("B", assignments.unconfirmedAssignments["exp"]?.id)
                    }
                }
            }
        }

    @Test
    fun `a variant that replaces one whose confirmation is in flight is confirmed too`() =
        runTest {
            Given("a postback for A in flight when a new config replaces A with B") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()
                assignments.choosePaywallVariants(triggersWithout("A"))

                When("B is presented before A's postback answers") {
                    assignments.present()
                    runCurrent()

                    Then("B is posted as well") {
                        coVerify(exactly = 2) { network.confirmAssignments(any()) }
                    }
                }

                When("both postbacks succeed") {
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    runCurrent()

                    Then("B is confirmed") {
                        assertEquals("B", confirmedOnDisk["exp"]?.id)
                        assertNull(assignments.unconfirmedAssignments["exp"])
                    }
                }
            }
        }

    @Test
    fun `a confirmation keeps the paywall a config fetch gave the variant meanwhile`() =
        runTest {
            Given("a postback for A in flight when a new config points A at another paywall") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()
                assignments.choosePaywallVariants(triggers("A", paywallOfA = "paywall-A2"))

                When("the postback succeeds") {
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    runCurrent()

                    Then("A is confirmed with the new paywall") {
                        assertEquals("paywall-A2", confirmedOnDisk["exp"]?.paywallId)
                    }
                }
            }
        }

    @Test
    fun `a kept variant takes its paywall from the current config`() =
        runTest {
            Given("a user given variant A") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))

                When("the config now points A at another paywall") {
                    assignments.choosePaywallVariants(triggers("A", paywallOfA = "paywall-A2"))

                    Then("the user keeps A, with the new paywall") {
                        assertEquals("paywall-A2", assignments.unconfirmedAssignments["exp"]?.paywallId)
                    }
                }
            }
        }

    @Test
    fun `assignments the server returns after a reset are not saved for the new user`() =
        runTest {
            Given("an assignments request in flight when the user is reset") {
                val reply = CompletableDeferred<Either<List<Assignment>, NetworkError>>()
                coEvery { network.getAssignments() } coAnswers { reply.await() }
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("B"))
                val request = backgroundScope.async { assignments.getAssignments(triggers("B")) }
                runCurrent()
                assignments.reset()
                assignments.choosePaywallVariants(triggers("B"))

                When("the previous user's assignments come back") {
                    reply.complete(Either.Success(listOf(Assignment("exp", "A"))))
                    request.await()

                    Then("the new user keeps their own variant, unconfirmed") {
                        assertNull(confirmedOnDisk["exp"])
                        assertEquals("B", assignments.unconfirmedAssignments["exp"]?.id)
                    }
                }
            }
        }

    @Test
    fun `a confirmation whose save lands after a reset cleared storage is taken back`() =
        runTest {
            Given("a postback in flight") {
                val assignments = assignments()
                assignments.choosePaywallVariants(triggers("A"))
                assignments.present()
                runCurrent()

                When("it succeeds, and the user is reset just before its save lands") {
                    beforeNextConfirmedSave = {
                        assignments.reset()
                        confirmedOnDisk.clear() // LocalStorage.reset, which follows
                    }
                    postbacks.removeAt(0).complete(Either.Success(Unit))
                    runCurrent()

                    Then("the previous user's assignment isn't left in storage") {
                        assertNull(confirmedOnDisk["exp"])
                        assertNull(unconfirmedOnDisk["exp"])
                    }
                }
            }
        }

    @Test
    fun `an unconfirmed variant is kept across config fetches and restarts`() =
        runTest {
            Given("a user given variant A, not confirmed yet") {
                assignments().choosePaywallVariants(triggers("A"))

                When("the config is fetched again, with all the weight now on B") {
                    val sameLaunch = assignments()
                    sameLaunch.choosePaywallVariants(triggers("A"))
                    sameLaunch.choosePaywallVariants(triggers("B"))

                    Then("the user keeps A") {
                        assertEquals("A", sameLaunch.unconfirmedAssignments["exp"]?.id)
                    }
                }

                When("the app launches again") {
                    val nextLaunch = assignments()

                    Then("the user still has A before the config arrives") {
                        assertEquals("A", nextLaunch.unconfirmedAssignments["exp"]?.id)
                    }
                    And("after it arrives") {
                        nextLaunch.choosePaywallVariants(triggers("B"))
                        assertEquals("A", nextLaunch.unconfirmedAssignments["exp"]?.id)
                    }
                }
            }
        }
}
