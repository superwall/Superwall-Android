package com.superwall.sdk.config

import android.content.Context
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.identity.IdentityManager
import com.superwall.sdk.misc.primitives.BaseContext
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.network.SuperwallAPI
import com.superwall.sdk.network.device.DeviceHelper
import com.superwall.sdk.paywall.manager.PaywallManager
import com.superwall.sdk.store.Entitlements
import com.superwall.sdk.store.StoreManager
import com.superwall.sdk.store.testmode.TestMode
import com.superwall.sdk.web.WebPaywallRedeemer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

interface ConfigContext : BaseContext<ConfigState, ConfigContext> {
    val context: Context
    val storeManager: StoreManager
    val entitlements: Entitlements
    val network: SuperwallAPI
    val deviceHelper: DeviceHelper
    val options: SuperwallOptions
    val paywallManager: PaywallManager
    val webPaywallRedeemer: () -> WebPaywallRedeemer
    val factory: ConfigManager.Factory
    val assignments: Assignments
    val paywallPreload: PaywallPreload
    val testMode: TestMode?
    val identityManager: (() -> IdentityManager)?
    val setSubscriptionStatus: ((SubscriptionStatus) -> Unit)?
    val awaitUtilNetwork: suspend () -> Unit

    /** A config refresh is in flight: another would race it and could apply the older answer last. */
    val refreshInFlight: AtomicBoolean

    /** A refresh asked for while one was in flight, run once it ends: null if none, else its `force`. */
    val queuedRefresh: AtomicReference<Boolean?>

    fun setTriggers(triggers: Map<String, Trigger>)
}
