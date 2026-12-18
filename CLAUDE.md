# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

This is the Superwall Android SDK - an open-source framework for remotely configuring paywalls and managing subscriptions in Android apps. The SDK provides a WebView-based paywall system with server-side configuration, A/B testing, and comprehensive analytics.

## Development Commands

### Building and Testing
```bash
# Build the project
./gradlew build

# Run unit tests
./gradlew test

# Run instrumentation tests (requires connected device/emulator)
./gradlew :app:connectedCheck

# Run integration tests with screenshot recording
./gradlew recordDebugAndroidTestScreenshots

# Build and publish SDK locally
./gradlew publishToMavenLocal

# Generate build info
./gradlew generateBuildInfo
```

### Code Quality
```bash
# Run linting (if available)
./gradlew lint

# Run code formatting (if available)
./gradlew ktlintFormat
```

### Testing
- Unit tests: `./gradlew :superwall:test`
- Integration tests: `./gradlew :app:connectedCheck`
- Screenshot tests use Dropshot library for UI regression testing
- Screenshot tests run on any API 33 emulator with Google Play signed in (`DeviceStateRule` forces the screen size, density and settings). Paywalls with products don't present without a Play account, so the device must be signed in: `scripts/play_login.sh` does it with the Maestro login flow. CI runs them on Firebase Test Lab for PRs into `main`. `screenshot-tests.yml` runs them on a Play emulator but is manual only, because Google asks for extra verification when the test account signs in from a GitHub-hosted runner
- Baselines are per device profile (`Emulator_Pixel_7_API_33_*` for emulators, `Google_Pixel_7_*` for the physical Pixel 7 on Firebase Test Lab), picked from the device by `ScreenshotDevice`. See `app/src/androidTest/README.md`

## Architecture Overview

### Core Components

**Main SDK Entry Point**: `superwall/src/main/java/com/superwall/sdk/Superwall.kt`
- Singleton configuration through `Superwall.configure()`
- Requires `Application`, `apiKey`, optional `PurchaseController`, `SuperwallOptions`, `ActivityProvider`
- Creates `DependencyContainer` which orchestrates all components

**Dependency Container**: `superwall/src/main/java/com/superwall/sdk/dependencies/DependencyContainer.kt`
- Central dependency injection container
- Implements multiple factory interfaces for clean separation
- Manages component lifecycle and inter-dependencies

**Key Managers**:
- `ConfigManager`: Fetches and caches remote configuration with retry logic
- `IdentityManager`: Handles user identity, attributes, and anonymous users
- `StoreManager`: Manages Google Play Billing integration and product fetching
- `PaywallManager`: Handles paywall presentation, caching, and lifecycle

### Paywall System

**Presentation Flow**:
1. `Superwall.register()` - Registers placement events
2. `TrackingLogic.canTriggerPaywall()` - Evaluates trigger conditions
3. `PaywallPresentationHandler` - Manages presentation logic
4. `PaywallView` - Custom FrameLayout hosting WebView-based paywalls

`SuperwallPaywallActivity` applies system-bar insets on the left, right and bottom:
padding on the drawer/modal container, margins on the fullscreen WebView. Assign
each dispatch's values (including zero) so rotation clears the previous side's
inset; keep existing top-inset behavior. Popups apply all four sides on their root.
Device regression coverage: `PaywallActivityInsetsTest` in `superwall/src/androidTest`;
run with three-button navigation and `-e navigationMode threebutton` to require a
landscape side bar, then repeat with gesture navigation.

**Teleport**: `superwall/src/main/java/com/superwall/sdk/web/TeleportManager.kt`
- A paywall page teleports (opens its checkout page in the browser) only for SDKs that advertise the `teleport` capability (`Capability.Teleport`); the paywall runtime gates on it in `sdkSupportsTeleport` (paywall-next), not on the version, since Android is on its own version line.
- The page sends `stripe_checkout_start` with the teleport's id, then `open_url_external` with `teleport: true`. `PaywallMessageHandler` remembers the id, tracks `teleport_open` and has `PaywallView.presentTeleport` draw the page's waiting screen before the browser opens. When the page finds the teleport paid it sends `stripe_checkout_complete`, and `WebPaywallRedeemer.redeemCheckout` polls `checkout/session/poll-redemption-result` until the server has redeemed the code, then finishes it in the paywall that reported it as a purchase (`transaction_complete`, dismissed only if the paywall says so).
- Act on `stripe_checkout_complete` / `_abandon` only from a page that has teleported (`TeleportProgress.hasTeleported`). On other web checkouts the page redeems the code itself and sends `open_deep_link` with a redeem link, so acting on both would redeem twice.
- Page messages arrive on the WebView's bridge thread, not the main thread: keep the handler's teleport state behind `updateTeleport` and hop to `mainScope` before touching views.
- `TeleportManager` keeps its state on a `SequentialActor` (`TeleportState`). The stored teleport is only written or deleted in an action on that queue (`Open`, `Forget`, `ClaimRecovery`), so opening a teleport can't fall between another one's read and delete. Don't touch `PendingTeleportStorage` from anywhere else.
- A recovery check claims one teleport (`TeleportState.recovery` holds its `teleportId`). `ClaimRecovery` refuses only while that same teleport is being read, so a check still out for a replaced teleport never blocks the newer one's.
- `PendingTeleport` records who opened it (`ownerAliasId`, `ownerUserId`, set in `teleportOpened`). `Open` doesn't store, and `ClaimRecovery` forgets, a teleport whose owner is no longer the current user, so a reset that lands while `Open` is queued can't hand it to the next user. One stored with no owner (written before these fields) is accepted.
- A web purchase finishes only in its `WebPurchaseTarget`: the presentation whose page reported it (`paywall.presentationId`), or for a recovered teleport the paywall that opened it (`PendingTeleport.paywallIdentifier`). The redeemer checks the target again before each thing it does to the paywall (spinner, trial work, `transaction_complete`, dismissal); entitlements are applied whatever is on screen.
- A checkout is redeemed for `PaidCheckout.requestedFor`, the user who was current when the page reported it or the recovery check started, and dropped once they no longer are (`RedemptionUser.isStill`: a reset or another app user ID; an anonymous user identified since still counts, as on iOS). `recover()` checks this, and that the teleport is still the one stored, again after every request.
- `redeem` and `redeemCheckout` both store `LatestRedemptionResponse`. Each holds `redemptionStoreMutex` from reading the stored codes until its answer is stored, so an older answer can't replace a newer one. Don't hold it while finishing in the paywall, which can wait on the user. A reset (or an identify that replaces a logged-in user) runs `clear()` in its identity action before it changes the identity, so checking the user before the store isn't enough. `storeIfStill` checks, stores, then checks again, and takes the access back out if the user is now being replaced (`IdentityState.isReplacingUser`, marked from when the action is queued until the identity has changed) or gone. No lock is shared with the identity queue. Call `willRedeemLink` and track `Redemptions` after the store. A poll answer with no code and no `status` is `Unfinished` (kept for recovery, as on iOS); `failed`, or `complete` without a code, settles it.
- The paywall's side of a teleport is on internal collaborators, `PaywallTeleportDelegate` (`PaywallView.teleportDelegate`) and `WebPurchasePaywall` (`WebPaywallRedeemer.purchasePaywall`), because `PaywallMessageHandlerDelegate` and `WebPaywallRedeemer.Factory` are public interfaces.
- Device coverage: `PaywallViewTeleportTest` in `superwall/src/androidTest` (waiting screen, the 500 ms limit, return links, teardown during the wait).
- The open teleport is saved in user-specific storage (`PendingTeleportStorage`) because the page isn't always there to finish it: the process can die in the browser, and a return link can destroy the paywall's activity. `TeleportManager.recover()` reads `checkout/teleport/status` on a return link, on foreground and when the page goes away, and skips it while the page that opened it is still on screen. Keep it user-specific, so a reset never credits the next user.
- Return links (`scheme://superwall/return`, `https://<sub>.superwall.link/app-link/superwall/return`) are handled by `DeepLinkRouter` before anything else: tracked as `teleport_return`, never as `deepLink_open`, and they don't dismiss the paywall. The SDK doesn't bring the paywall's activity back to the front; the app's deep link activity does whatever it does.
- `teleport_watch_start` / `_end` are parsed and ignored (iOS checks the teleport natively while the page is frozen behind Safari; here `recover()` covers it).

**Rule Evaluation**: `superwall/src/main/java/com/superwall/sdk/paywall/presentation/rule_logic/`
- CEL (Common Expression Language) evaluator for complex rules
- JavaScript fallback for rule evaluation
- User/device attribute matching for targeting

### Billing Integration

**Transaction Management**: `superwall/src/main/java/com/superwall/sdk/store/transactions/TransactionManager.kt`
- Supports internal paywall purchases, external purchases, and observer mode
- Google Play Billing wrapper with connection lifecycle management
- Purchase state tracking and restoration functionality

**Purchase Sources**:
- `Internal`: Purchases from within paywalls
- `ExternalPurchase`: Direct API purchases
- `ObserverMode`: Tracking external purchases

### Storage and Caching

**Local Storage**: `superwall/src/main/java/com/superwall/sdk/storage/LocalStorage.kt`
- SharedPreferences for configuration caching
- SQLite (Room) for complex data storage
- Multi-layer caching strategy (memory, disk, network)

**Cache Types**:
- Config caching with refresh mechanisms
- Paywall content and asset caching
- Product caching to reduce API calls
- A/B test assignment persistence

### Analytics and Tracking

**Event System**: `superwall/src/main/java/com/superwall/sdk/analytics/internal/Tracking.kt`
- Comprehensive event tracking with internal and user-initiated events
- Session management and device classification
- Event queuing for batch network transmission
- Delegate notification system for custom event handling

**Push notification tokens**: `superwall/src/main/java/com/superwall/sdk/notifications/`
- `NotificationTokenManager` reports the FCM token and notification permission in a `notification_token` event, and opens in `notification_open`. The app passes the token in (`setPushToken`); the SDK has no Firebase dependency.
- Both are `PrivateSuperwallEvent`s, not `SuperwallEvent`s: they go through the normal events queue but never reach the delegate, implicit triggers or the on-device event store, because customers forward delegate events to their own analytics. Anything sensitive the SDK sends must be a private event.
- Their params are sent unprefixed and the events encoder leaves map keys alone, so the camelCase keys are the wire keys the server reads; don't rename them.
- Nothing is sent until the `user_notifications` flag is on, but the state is kept in app-specific storage (surviving `reset()`) and flushed when the flag turns on. The state is re-sent when it or the identity changes, otherwise once a day.
- Whether tracking is on is read from `EventsQueue.trackingBehavior`, not the options: the queue applies a new behavior after `Superwall.eventTrackingBehavior` changes, and the manager re-sends when the queue turns tracking back on. Reading the options would mark a state sent that the queue dropped.
- Logs reach `SuperwallDelegate.handleLog` at every level, so never log event parameters or stored values (a failed `/events` request logs only event names and count; a cache decode failure only the key).

## Key Extension Points

### Delegate System
**SuperwallDelegate**: Primary interface for SDK events and lifecycle callbacks
- `handleSuperwallEvent()`: All Superwall events
- `subscriptionStatusDidChange()`: Subscription state changes
- `willPresentPaywall()` / `didPresentPaywall()`: Paywall lifecycle
- `handleCustomPaywallAction()`: Custom paywall actions

### Purchase Controller
**PurchaseController**: Custom purchase handling interface
- `purchase()`: Handle purchase requests
- `restorePurchases()`: Handle restoration
- Supports both automatic and manual purchase flows

### Public API
- `Superwall.register()`: Register placement events
- `Superwall.identify()`: User identification
- `Superwall.setUserAttributes()`: User property management
- `Superwall.purchase()`: Direct purchase API
- `Superwall.restorePurchases()`: Restore functionality

## Module Structure

- **superwall/**: Main SDK module
- **superwall-compose/**: Jetpack Compose integration
- **app/**: Demo app with integration tests
- **example/**: Example implementations with different configurations
- **buildSrc/**: Build configuration and scripts

## Development Notes

### Thread Safety
- Extensive use of Kotlin Coroutines with proper scoping
- `IOScope` for network operations, `MainScope` for UI updates
- Shared mutable state lives in actors, not behind locks. See "State and concurrency: the actor model" below.

### State and concurrency: the actor model

Identity, config, ad consent, the billing connection, device IP, MMP attribution and the paywall
cache each keep their state in a `SequentialActor` (`superwall/src/main/java/com/superwall/sdk/misc/primitives/`).
Code in or around these managers follows these rules. PRs that break them are sent back.

- **No locks.** No `synchronized`, `Mutex`, `ReentrantLock`, lock objects or "claim" flags to
  coordinate a manager's state. If two callers can race, the decision belongs in an action on the
  actor's queue, which runs one at a time in dispatch order.
- **State goes in the state class.** A counter, flag or "in flight" marker that the manager's
  behaviour depends on is a field of its state (`IdentityState`, `ConfigState`, ...), changed by a
  reducer. It is not an `AtomicInteger`/`AtomicBoolean`/`@Volatile var` on the manager or its context.
- **Reducers change state, actions decide.** A `Reducer` (`Updates`) is a pure `(State) -> State`
  and must be safe to apply at any time: write it so it leaves states it doesn't apply to alone.
  A `TypedAction` (`Actions`) reads the state, decides, and calls `update(reducer)`.
- **Never read-then-write outside the queue.** `actor.update(...)` from a caller's thread after
  reading `actor.state.value` is a race, however it is guarded. Dispatch an action instead.
- **Slow work leaves the queue.** Requests that can take long go in `sideEffect { }` and report
  back with `effect(Action)`; the action re-checks the state when it runs, since it may have moved on.
- **Waiting is on the state.** A caller that needs a transition to have happened uses
  `immediateUntil(action) { state -> ... }` or `actor.state.first { ... }`; it does not flip the
  state itself so that it can return synchronously. Such callers are `suspend`.
- **Queued actions say what they answer.** An action that can be dispatched several times for one
  event carries what it was dispatched for and does nothing if the state has moved past it
  (`ConfigState.Actions.RetryFailedFetch(failure)` only fetches while `failure` is still the state).
- **Dispatch modes.** `effect` queues and returns; `immediate` queues and suspends until the action
  has finished (inline when already on the queue); `immediateUntil` queues and suspends until the
  state matches.

Code with no actor (the WebView message handler, `RequestExecutor`) may keep a small lock or
atomic cell where one already exists, but look first for an existing state holder to put the value in.

### Public API changes
- Don't add an Android `Context` (or other SDK-internal dependency) to a public method because the
  implementation happens to need one. Get it from `DependencyContainer`.
- Extend public classes additively: an optional constructor parameter with `@JvmOverloads` rather
  than a new overload plus a deprecation. Adding a method to a public `interface`/`fun interface` is a break.
- `superwall/api/superwall.api` is behind the code and `apiCheck` is not run in CI. Running
  `./gradlew :superwall:apiDump` regenerates unrelated entries: commit only the lines your change causes.
- Anything that changes what is stored or sent (attribute keys, storage keys, event params, headers,
  date formats) must say what happens to an existing install that updates the SDK, and keep sending
  legacy names where the server or paywalls may still read them.

### Changes and PRs
- Unreleased changes go under the top heading of `CHANGELOG.md`, which matches `version.env`.
  Write entries for app developers: what changed for them, not how.
- Don't reformat code you aren't changing, and don't bulk-run ktlint over existing files.
- Before pushing to a PR branch, `git fetch` and check whether it moved (contributors and the
  coverage-badge bot push to it). Merge; don't force-push someone else's branch.
- When a push changes how something works, update the PR description in the same pass.

### Network Layer
- Modular service architecture with retry mechanisms
- Environment-specific endpoints and configuration
- Request/response factories for type safety

### Error Handling
- Comprehensive error tracking and recovery mechanisms
- Graceful degradation when network/services are unavailable
- User-facing error messages through delegate system

### Security
- No hardcoded API keys or secrets in source code
- Secure handling of purchase verification
- Proper ProGuard rules for release builds

## Testing Strategy

### Unit Tests
- Located in `src/test/` directories
- Mock-based testing using MockK
- Use Given/When/Then DSL (`com/superwall/sdk/utils.kt`)
- Focus on business logic and data transformations
- Run with `./gradlew :superwall:testDebugUnitTest` (add `--tests 'com.superwall.sdk.config.*'` to narrow)
- A fix comes with a test that fails without it. Reducers get direct tests (`ConfigStateReducerTest`, `IdentityStateReducerTest`)
- Actor tests use the production `SequentialActor` with the manager's interceptors installed
  (`IdentityPendingInterceptor`, `IdentityPersistenceInterceptor`). Don't assert on state straight
  after a non-suspending call: wait for it (`actor.state.first { ... }` inside `withTimeout`)
- An actor on `Dispatchers.Unconfined` (as in `ConfigManagerTest`) runs each action as it is
  dispatched, so to test several actions queued for one event, dispatch them for the same captured state
- WebView and renderer behaviour can't be shown with mocks: use a device test in
  `superwall/src/androidTest`, run with
  `./gradlew :superwall:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=<fully.qualified.Test>`

### Integration Tests
- Located in `app/src/androidTest/`
- Real device/emulator testing
- Use Given/When/Then DSL (`superwall/src/androidTest/java/utils.kt`)
- Screenshot regression testing with Dropshot. A `step` waits for the screen to stop changing before it captures, so don't add a sleep before a screenshot
- Tests about whether a paywall presents check the recorded events as well as the screenshot (`timeline = { assertPaywallPresented() }`, `TimelineExpectations.kt`)
- Before changing these tests or their helpers, read "Things that have gone wrong before" in `app/src/androidTest/README.md` (subscription status needs a purchase controller, back doesn't close older paywalls, the shimmer wait returns at once with no paywall)
- End-to-end paywall presentation and purchase flows

### Test Configuration
- Tests require connected Android device or emulator
- API 33 is required for screenshot tests; the baselines are recorded on it
- Test orchestrator used for reliable test execution

## Common Patterns

### Dependency Injection
- Factory pattern implementation through `DependencyContainer`
- Interface-based design for testability
- Lazy initialization where appropriate

### Async Operations
- Coroutines with structured concurrency
- Flow-based reactive programming
- Proper cancellation and timeout handling
- MainScope and IoScope custom wrappers

### Configuration Management
- Remote configuration with local fallbacks
- Versioning and migration support
- Feature flags for gradual rollouts

### State Management
- Immutable data classes for state representation
- Event-driven state transitions
- Proper lifecycle management for Android components
