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
- Tests require API 33 Pixel 7 emulator for consistent screenshot results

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
- The page sends `stripe_checkout_start` with the teleport's id, then `open_url_external` with `teleport: true`. `PaywallMessageHandler` remembers the id, tracks `teleport_open` and has `PaywallView.presentTeleport` draw the page's waiting screen before the browser opens. When the page finds the teleport paid it sends `stripe_checkout_complete`, and `WebPaywallRedeemer.redeemCheckout` polls `checkout/session/poll-redemption-result` until the server has redeemed the code, then finishes it in the paywall as a purchase (`transaction_complete`, dismissed only if the paywall says so).
- Act on `stripe_checkout_complete` / `_abandon` only from a page that has teleported (`TeleportProgress.hasTeleported`). On other web checkouts the page redeems the code itself and sends `open_deep_link` with a redeem link, so acting on both would redeem twice.
- Page messages arrive on the WebView's bridge thread, not the main thread: keep the handler's teleport state behind `updateTeleport` and hop to `mainScope` before touching views.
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
- Thread-safe operations using single-threaded executors where needed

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

### Integration Tests
- Located in `app/src/androidTest/`
- Real device/emulator testing
- Use Given/When/Then DSL (`superwall/src/androidTest/java/utils.kt`)
- Screenshot regression testing with Dropshot
- End-to-end paywall presentation and purchase flows

### Test Configuration
- Tests require connected Android device or emulator
- Pixel 7 API 33 recommended for consistent results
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
