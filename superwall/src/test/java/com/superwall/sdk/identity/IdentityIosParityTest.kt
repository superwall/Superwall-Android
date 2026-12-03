package com.superwall.sdk.identity

import com.superwall.sdk.SdkContext
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.primitives.SequentialActor
import com.superwall.sdk.misc.sha256MappedToRange
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.config.RawFeatureFlag
import com.superwall.sdk.storage.AppUserId
import com.superwall.sdk.storage.SeedAwaitsConfig
import com.superwall.sdk.storage.Storable
import com.superwall.sdk.storage.Storage
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Identity behaviour that has to match the iOS SDK, on the production [SequentialActor], with a
 * config that arrives only when the test says so.
 */
class IdentityIosParityTest {
    private class MemoryStorage : Storage {
        val map = ConcurrentHashMap<String, Any>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> read(storable: Storable<T>): T? = map[storable.key] as T?

        override fun <T : Any> write(
            storable: Storable<T>,
            data: T,
        ) {
            map[storable.key] = data
        }

        override fun <T : Any> delete(storable: Storable<T>) {
            map.remove(storable.key)
        }

        override fun clean() = map.clear()
    }

    private class LateConfig : SdkContext {
        val config = CompletableDeferred<Config>()

        fun deliver(seedOn: Boolean) {
            config.complete(
                Config.stub().copy(rawFeatureFlags = listOf(RawFeatureFlag("enable_userid_seed", seedOn))),
            )
        }

        override suspend fun reevaluateTestMode(
            appUserId: String?,
            aliasId: String?,
        ) {}

        override suspend fun fetchAssignments() {
            config.await()
        }

        override suspend fun awaitConfig(): Config? = config.await()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storage = MemoryStorage()
    private val events = CopyOnWriteArrayList<String>()
    private val actors = mutableListOf<SequentialActor<IdentityContext, IdentityState>>()

    @After
    fun tearDown() {
        actors.forEach { it.close() }
        scope.cancel()
    }

    private fun manager(
        sdkContext: SdkContext,
        options: SuperwallOptions = SuperwallOptions(),
    ): IdentityManager {
        val actor = SequentialActor<IdentityContext, IdentityState>(createInitialIdentityState(storage, "X"), scope)
        actors += actor
        IdentityPendingInterceptor.install(actor)
        IdentityPersistenceInterceptor.install(actor, storage)
        return IdentityManager(
            storage = storage,
            options = { options },
            ioScope = IOScope(scope.coroutineContext),
            notifyUserChange = {},
            completeReset = {
                storage.clean()
                events.add("reset")
            },
            tracker = { event ->
                when (event) {
                    is InternalSuperwallEvent.IdentityAlias -> events.add("identity_alias")
                    is InternalSuperwallEvent.Attributes ->
                        events.add("user_attributes:" + (event.audienceFilterParams["appUserId"] as? String ?: "-"))
                    else -> Unit
                }
            },
            webPaywallRedeemer = { mockk(relaxed = true) },
            actor = actor,
            sdkContext = sdkContext,
        ).also { it.configure(neverCalledStaticConfig = false) }
    }

    private fun IdentityManager.awaitReady() =
        runBlocking {
            withTimeout(5_000) { actor.state.first { it.isReady && !it.hasPendingIdentityResolution } }
        }

    /** Waits until the actor has handled the calls made so far and the state shows it. */
    private fun IdentityManager.awaitState(predicate: (IdentityState) -> Boolean) =
        runBlocking { withTimeout(5_000) { actor.state.first(predicate) } }

    @Test
    fun `attributes set straight after identify land on the identified user`() {
        val manager = manager(LateConfig())

        manager.identify("user-i")
        manager.mergeUserAttributes(mapOf("plan" to "pro"))
        manager.awaitState { it.appUserId == "user-i" && it.userAttributes["plan"] == "pro" }

        assertEquals("user-i", manager.appUserId)
        assertEquals("user-i", manager.userId)
        assertEquals("pro", manager.userAttributes["plan"])
        assertEquals("user-i", storage.read(AppUserId))
    }

    @Test
    fun `later identity changes don't wait for a config that hasn't arrived`() {
        val manager = manager(LateConfig())

        manager.identify("u1")
        manager.identify("u2")
        manager.mergeUserAttributes(mapOf("a" to "x"))
        manager.awaitState { it.appUserId == "u2" && it.userAttributes["a"] == "x" }

        assertEquals("u2", manager.appUserId)
        assertEquals("x", manager.userAttributes["a"])
    }

    @Test
    fun `a seed derived for a user who has logged out isn't applied to the anonymous user`() {
        val config = LateConfig()
        val manager = manager(config)

        manager.identify("u1")
        manager.awaitState { it.appUserId == "u1" }
        manager.reset()
        manager.awaitState { it.appUserId == null }
        val anonymousSeed = manager.seed
        config.deliver(seedOn = true)
        manager.awaitReady()

        assertNull(manager.appUserId)
        assertEquals(anonymousSeed, manager.seed)
        assertFalse(manager.actor.state.value.userAttributes.containsKey(Keys.APP_USER_ID))
    }

    @Test
    fun `a seed left waiting on the config is derived on the next launch`() {
        manager(LateConfig()).apply {
            identify("u1")
            awaitState { it.appUserId == "u1" }
        }
        assertEquals(true, storage.read(SeedAwaitsConfig))

        // Next launch: the config arrives this time.
        val config = LateConfig()
        val relaunched = manager(config)
        config.deliver(seedOn = true)
        relaunched.awaitReady()

        assertEquals("u1", relaunched.appUserId)
        assertEquals("u1".sha256MappedToRange(), relaunched.seed)
        assertFalse(storage.read(SeedAwaitsConfig) == true)
    }

    @Test
    fun `switching user sends one user_attributes event, for the new user`() {
        val config = LateConfig()
        config.deliver(seedOn = false)
        val manager = manager(config)
        manager.identify("u1")
        manager.awaitReady()
        Thread.sleep(100)
        events.clear()

        manager.identify("u2")
        manager.awaitReady()
        Thread.sleep(100)

        assertEquals(
            listOf("identity_alias", "reset", "user_attributes:u2"),
            events.sorted(),
        )
    }

    @Test
    fun `seed resolution sends user_attributes only when the seed changes`() {
        // The anonymous user's random seed happens to be the one u1's id maps to.
        storage.write(com.superwall.sdk.storage.Seed, "u1".sha256MappedToRange()!!)
        val config = LateConfig()
        config.deliver(seedOn = true)
        val manager = manager(config)

        manager.identify("u1")
        manager.awaitReady()
        Thread.sleep(100)

        assertEquals("u1".sha256MappedToRange(), manager.seed)
        assertEquals(listOf("user_attributes:u1"), events.filter { it.startsWith("user_attributes") })
    }

    @Test
    fun `enableUserIdSeed derives the seed without waiting for the config`() {
        val manager = manager(LateConfig(), SuperwallOptions().apply { enableUserIdSeed = true })

        manager.identify("supabase-user-123")
        manager.awaitReady()

        assertEquals("supabase-user-123", manager.appUserId)
        assertEquals(71, manager.seed)
        assertEquals(71, manager.userAttributes[Keys.SEED])
        assertNull(storage.read(SeedAwaitsConfig))
    }

    /** Config arrives with seeds off; each fetchAssignments call waits for its own signal. */
    private class GatedAssignments : SdkContext {
        val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

        override suspend fun reevaluateTestMode(
            appUserId: String?,
            aliasId: String?,
        ) {}

        override suspend fun fetchAssignments() {
            val gate = CompletableDeferred<Unit>()
            gates += gate
            gate.await()
        }

        override suspend fun awaitConfig(): Config? =
            Config.stub().copy(rawFeatureFlags = listOf(RawFeatureFlag("enable_userid_seed", false)))
    }

    @Test
    fun `an earlier identify's restored assignments don't end a later one's`() {
        val sdkContext = GatedAssignments()
        val manager = manager(sdkContext)
        val restore = IdentityOptions(restorePaywallAssignments = true)

        manager.identify("a", restore)
        runBlocking { withTimeout(5_000) { while (sdkContext.gates.size < 1) kotlinx.coroutines.delay(10) } }
        manager.identify("b", restore)
        runBlocking { withTimeout(5_000) { while (sdkContext.gates.size < 2) kotlinx.coroutines.delay(10) } }
        // a's fetch ends while b's is still running.
        sdkContext.gates.first().complete(Unit)
        Thread.sleep(200)

        val state = manager.actor.state.value
        assertEquals("b", state.appUserId)
        assertTrue(
            "b's restore should still be pending: ${state.pending}",
            IdentityState.Pending.Assignments in state.pending,
        )
        assertFalse(state.isReady)

        sdkContext.gates.forEach { it.complete(Unit) }
        manager.awaitReady()
    }

    @Test
    fun `switching user never publishes a ready anonymous identity`() {
        val manager = manager(LateConfig(), SuperwallOptions().apply { enableUserIdSeed = true })
        manager.identify("u1")
        manager.awaitReady()
        val readyAnonymous = java.util.concurrent.atomic.AtomicBoolean(false)
        manager.actor.onUpdate { reducer, next ->
            next(reducer)
            val state = manager.actor.state.value
            if (state.isReady && state.appUserId == null) readyAnonymous.set(true)
        }

        manager.identify("u2")
        manager.awaitReady()

        assertEquals("u2", manager.appUserId)
        assertFalse("an anonymous identity was ready mid-switch", readyAnonymous.get())
    }
}
