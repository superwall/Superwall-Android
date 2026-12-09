package com.superwall.sdk.paywall.view

import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.paywall.PaywallPresentationStyle
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.TriggerRuleOccurrence
import com.superwall.sdk.paywall.manager.PaywallCacheLogic
import com.superwall.sdk.paywall.presentation.PaywallCloseReason
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.paywall.presentation.internal.PresentationRequest
import com.superwall.sdk.paywall.presentation.internal.state.PaywallResult
import com.superwall.sdk.paywall.presentation.internal.state.PaywallState
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.survey.SurveyPresentationResult
import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.Date
import java.util.UUID

data class PaywallViewState(
    val paywall: Paywall,
    val locale: String,
    val customerInfo: CustomerInfo = CustomerInfo.empty(),
    val request: PresentationRequest? = null,
    val presentationStyle: PaywallPresentationStyle = paywall.presentation.style,
    val paywallStatePublisher: MutableSharedFlow<PaywallState>? = null,
    val paywallResult: PaywallResult? = null,
    // / Stores the completion block when calling dismiss.
    val dismissCompletionBlock: (() -> Unit)? = null,
    val callbackInvoked: Boolean = false,
    val viewCreatedCompletion: ((Boolean) -> Unit)? = null,
    // / Defines when Browser is presenting in app.
    val isBrowserViewPresented: Boolean = false,
    val interceptTouchEvents: Boolean = false,
    // / Whether the survey was shown, not shown, or in a holdout. Defaults to not shown.
    val surveyPresentationResult: SurveyPresentationResult = SurveyPresentationResult.NOSHOW,
    val loadingState: PaywallLoadingState = PaywallLoadingState.Unknown,
    // / Defines whether the view is being presented or not.
    val isPresented: Boolean = false,
    val closedForBackground: Boolean = false,
    val presentationWillPrepare: Boolean = true,
    val presentationDidFinishPrepare: Boolean = false,
    // / `true` once the webview has run out of ways to load this paywall (every URL and retry
    // / used up, or `paywalls.timeoutAfter` passed). Cleared when a new load starts.
    val webviewFailedToLoad: Boolean = false,
    // / `true` if there's a survey to complete and the paywall is displayed in a modal style.
    val didDisableSwipeForSurvey: Boolean = false,
    // / If the user match a rule with an occurrence, this needs to be saved on paywall presentation.
    val unsavedOccurrence: TriggerRuleOccurrence? = null,
    val useMultipleUrls: Boolean = false,
    val crashRetries: Int = 0,
    // / The timestamp when the paywall was opened (presented to user). Used for calculating shimmer visible duration.
    val lastOpen: Date? = null,
    // / `true` once a `paywall_open` has been tracked under the current `paywall.presentationId`.
    // / Deliberately survives [Updates.CleanupAfterDestroy]: a consumed id stays consumed, so the
    // / next presentation of this cached view mints a new one in [Updates.BeginPresentation].
    val presentationIdOpened: Boolean = false,
) {
    val info: PaywallInfo
        get() =
            paywall
                .getInfo(request?.presentationInfo?.eventData)
                .copy(customerInfo = customerInfo)

    internal val cacheKey: String = PaywallCacheLogic.key(paywall.identifier, locale)

    override fun toString(): String =
        """PaywallViewState(
            |  paywallId: ${paywall.identifier}
            |  presentationStyle: $presentationStyle
            |  loadingState: $loadingState
            |  isPresented: $isPresented
            |  closedForBackground: $closedForBackground
            |  presentationWillPrepare: $presentationWillPrepare
            |  presentationDidFinishPrepare: $presentationDidFinishPrepare
            |  webviewFailedToLoad: $webviewFailedToLoad
            |  callbackInvoked: $callbackInvoked
            |  isBrowserViewPresented: $isBrowserViewPresented
            |  interceptTouchEvents: $interceptTouchEvents
            |  surveyPresentationResult: $surveyPresentationResult
            |  paywallResult: $paywallResult
            |  hasRequest: ${request != null}
            |  hasStatePublisher: ${paywallStatePublisher != null}
            |  hasUnsavedOccurrence: ${unsavedOccurrence != null}
            |  hasViewCreatedCompletion: ${viewCreatedCompletion != null}
            |  hasDismissCompletionBlock: ${dismissCompletionBlock != null}
            |  useMultipleUrls: $useMultipleUrls
            |)
        """.trimMargin()

    sealed class Updates(
        val transform: (PaywallViewState) -> PaywallViewState,
    ) {
        /**
         * @param includeFeatureGating Whether to take [from]'s feature gating. Only a request that
         * will present the view does: a result check must not change the gating of a paywall on
         * screen, which may have taken on the gating of the paywall it replaced. iOS binds the
         * gating when a presentation claims the view.
         */
        class MergePaywall
            @JvmOverloads
            constructor(
                val from: Paywall,
                val includeFeatureGating: Boolean = false,
            ) : Updates({ state ->
                    val base = state.paywall
                    val merged =
                        base.copy(
                            _productItemsV3 = from._productItemsV3,
                            productVariables = from.productVariables,
                            swProductVariablesTemplate = from.swProductVariablesTemplate,
                            isFreeTrialAvailable = from.isFreeTrialAvailable,
                            productsLoadingInfo = from.productsLoadingInfo,
                            // A paywall an implicit trigger shows in place of another takes on the
                            // replaced paywall's gating (see PaywallRequestManager), as on iOS.
                            featureGating = if (includeFeatureGating) from.featureGating else base.featureGating,
                        )
                    // Note: `experiment`, `presentationSourceType` and `presentationId` are deliberately
                    // NOT merged here. The view is cached per paywall identifier and shared by every
                    // campaign that uses the paywall, and this merge runs before the caller binds its
                    // request. A second request for the same paywall (e.g. getPaywall/getPresentationResult
                    // while an implicit presentation is in flight) would otherwise overwrite the metadata
                    // the first presentation reports. Experiment and source are bound atomically with
                    // the request in [SetRequest]; the id is owned by [BeginPresentation].
                    // Update productItems via setter to also refresh related fields.
                    merged.productItems = from.productItems
                    state.copy(paywall = merged)
                })

        class SetCustomerInfo(
            val customerInfo: CustomerInfo,
        ) : Updates({ state ->
                state.copy(customerInfo = customerInfo)
            })

        /**
         * Binds a presentation request to the view. The experiment and presentation source are
         * bound in the same transition as the request so that [PaywallViewState.info] never
         * combines one request's placement with another request's experiment. This is the only
         * place they are written; [MergePaywall] deliberately leaves them alone.
         *
         * The presentation id is *not* touched here. Binding a request is not a presentation
         * boundary: the same cached view can be re-bound while it is on screen (a `getPaywall()`
         * call for a paywall that is already presented), and the view cannot tell that apart from
         * the next presentation starting. The id is owned by [BeginPresentation].
         *
         * @param experiment The experiment this request resolved to. Required so a caller cannot
         * silently inherit whatever the shared cached view was last bound to.
         */
        class SetRequest(
            val req: PresentationRequest,
            val publisher: MutableSharedFlow<PaywallState>?,
            val occurrence: TriggerRuleOccurrence?,
            val experiment: Experiment?,
        ) : Updates({ state ->
                state.copy(
                    paywall =
                        state.paywall.copy(
                            experiment = experiment,
                            presentationSourceType = req.presentationSourceType,
                        ),
                    request = req,
                    paywallStatePublisher = publisher,
                    unsavedOccurrence = occurrence,
                )
            })

        /**
         * Marks the start of a presentation. A presentation is identified by its `paywall_open`:
         * if the current id has already been reported by one (see [SetLastOpen]), or the view
         * never got one at fetch time, a new id is minted here. Otherwise the id is kept, so a
         * fresh view's load events and its first open share the id minted at fetch time.
         *
         * Idempotent between opens, so it can run both when a presentation is being prepared
         * ([PaywallView.beforeViewCreated]) and when the view is created ([PaywallView.onViewCreated]).
         * Everything tracked between two opens - `paywall_close`, `transaction_*` - keeps the id
         * of the open that preceded it, even if the view was re-bound in between.
         */
        object BeginPresentation : Updates({ state ->
            if (state.presentationIdOpened || state.paywall.presentationId == null) {
                state.copy(
                    paywall = state.paywall.copy(presentationId = UUID.randomUUID().toString()),
                    presentationIdOpened = false,
                )
            } else {
                state
            }
        })

        class SetPresentationConfig(
            val styleOverride: PaywallPresentationStyle?,
            val completion: ((Boolean) -> Unit)?,
        ) : Updates({ state ->
                state.copy(
                    presentationStyle =
                        if (styleOverride != null && styleOverride !is PaywallPresentationStyle.None) {
                            styleOverride
                        } else {
                            state.paywall.presentation.style
                        },
                    viewCreatedCompletion = completion,
                )
            })

        object PresentationWillBegin : Updates({ state ->
            state.copy(
                paywall = state.paywall.copy(closeReason = PaywallCloseReason.None),
                callbackInvoked = false,
            )
        })

        object ShimmerStarted : Updates({ state ->
            state.copy(
                paywall =
                    state.paywall.copy(
                        shimmerLoadingInfo =
                            state.paywall.shimmerLoadingInfo.copy(startAt = Date()),
                    ),
                presentationWillPrepare = false,
            )
        })

        object ResetPresentationPreparations : Updates({ state ->
            state.copy(
                presentationWillPrepare = true,
                presentationDidFinishPrepare = false,
            )
        })

        class InitiateDismiss(
            val result: PaywallResult,
            val closeReason: PaywallCloseReason,
            val completion: (() -> Unit)?,
        ) : Updates({ state ->
                state.copy(
                    paywall = state.paywall.copy(closeReason = closeReason),
                    dismissCompletionBlock = completion,
                    paywallResult = result,
                )
            })

        object CallbackInvoked : Updates({ state ->
            state.copy(callbackInvoked = true)
        })

        class UpdateSurveyState(
            val result: SurveyPresentationResult,
        ) : Updates({ state ->
                state.copy(surveyPresentationResult = result)
            })

        object CleanupAfterDestroy : Updates({ state ->
            state.dismissCompletionBlock?.invoke()
            state.copy(
                paywallResult = null,
                isPresented = false,
                dismissCompletionBlock = null,
                lastOpen = null,
                closedForBackground = false,
            )
        })

        class SetClosedForBackground(
            val closed: Boolean,
        ) : Updates({ state ->
                state.copy(closedForBackground = closed)
            })

        object ClearViewCreatedCompletion : Updates({ state ->
            state.copy(viewCreatedCompletion = null)
        })

        object ClearUnsavedOccurrence : Updates({ state ->
            state.copy(unsavedOccurrence = null)
        })

        object SetPresentedAndFinished : Updates({ state ->
            state.copy(
                isPresented = true,
                presentationDidFinishPrepare = true,
            )
        })

        /**
         * Sets the lastOpen timestamp when the paywall is opened.
         * Used for calculating shimmer visible duration (matching iOS behavior).
         */
        object SetLastOpen : Updates({ state ->
            state.copy(lastOpen = Date(), presentationIdOpened = true)
        })

        object ShimmerEnded : Updates({ state ->
            state.copy(
                paywall =
                    state.paywall.copy(
                        shimmerLoadingInfo =
                            state.paywall.shimmerLoadingInfo.copy(endAt = Date()),
                    ),
            )
        })

        object WebLoadingStarted : Updates({ state ->
            val current = state.paywall.webviewLoadingInfo
            val updated = if (current.startAt == null) current.copy(startAt = Date()) else current
            state.copy(
                paywall = state.paywall.copy(webviewLoadingInfo = updated),
                webviewFailedToLoad = false,
            )
        })

        object WebLoadingFailed : Updates({ state ->
            val current = state.paywall.webviewLoadingInfo
            val updated = if (current.failAt == null) current.copy(failAt = Date()) else current
            state.copy(paywall = state.paywall.copy(webviewLoadingInfo = updated))
        })

        /** The webview has no load attempts left; see [PaywallViewState.webviewFailedToLoad]. */
        object WebLoadingExhausted : Updates({ state ->
            state.copy(webviewFailedToLoad = true)
        })

        class WebLoadingEnded(
            val endAt: Date,
        ) : Updates({ state ->
                state.copy(
                    paywall =
                        state.paywall.copy(
                            webviewLoadingInfo =
                                state.paywall.webviewLoadingInfo.copy(endAt = endAt),
                        ),
                )
            })

        class SetPaywallJsVersion(
            val version: String?,
        ) : Updates({ state ->
                state.copy(paywall = state.paywall.copy(paywalljsVersion = version))
            })

        class SetInterceptTouchEvents(
            val intercept: Boolean,
        ) : Updates({ state ->
                state.copy(interceptTouchEvents = intercept)
            })

        class SetBrowserPresented(
            val presented: Boolean,
        ) : Updates({ state ->
                state.copy(isBrowserViewPresented = presented)
            })

        class SetLoadingState(
            val newState: PaywallLoadingState,
        ) : Updates({ state ->
                state.copy(loadingState = newState)
            })

        /**
         * Puts the purchase spinner up over a paywall that is ready. A paywall in any other
         * loading state, such as one whose page is loading again, is left as it is.
         */
        internal object BeginPurchaseLoading : Updates({ state ->
            if (state.loadingState is PaywallLoadingState.Ready) {
                state.copy(loadingState = PaywallLoadingState.LoadingPurchase)
            } else {
                state
            }
        })

        /**
         * Takes the purchase spinner down, if it's still up. A loading state set since, such as
         * by the page loading again, is left as it is, so the paywall isn't marked ready early.
         */
        internal object EndPurchaseLoading : Updates({ state ->
            if (state.loadingState is PaywallLoadingState.LoadingPurchase) {
                state.copy(loadingState = PaywallLoadingState.Ready)
            } else {
                state
            }
        })

        object ClearStatePublisher : Updates({
            it.copy(paywallStatePublisher = null)
        })

        object CrashRetry : Updates({
            it.copy(crashRetries = it.crashRetries + 1)
        })

        object ResetCrashRetry : Updates({
            it.copy(crashRetries = 0)
        })

        /**
         * Updates the paywall state with data retrieved from the webview on dismiss.
         */
        class SetPaywallState(
            val state: Map<String, Any>,
        ) : Updates({ viewState ->
                val dropStyle = state.filterNot { it.key == "style" }
                viewState.copy(paywall = viewState.paywall.copy(state = dropStyle))
            })

        /**
         * Hides or displays the paywall spinner.
         *
         * @param isHidden A Boolean indicating whether to show or hide the spinner.
         */

        data class ToggleSpinner(
            val hidden: Boolean,
        ) : Updates({ state ->
                when {
                    hidden -> {
                        if (state.loadingState is PaywallLoadingState.ManualLoading ||
                            state.loadingState is PaywallLoadingState.LoadingPurchase
                        ) {
                            state.copy(loadingState = PaywallLoadingState.Ready)
                        } else {
                            state
                        }
                    }

                    else -> {
                        if (state.loadingState is PaywallLoadingState.Ready) {
                            state.copy(
                                loadingState =
                                    PaywallLoadingState.ManualLoading,
                            )
                        } else {
                            state
                        }
                    }
                }
            })
    }
}
