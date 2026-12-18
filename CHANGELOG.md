# CHANGELOG

The changelog for `Superwall`. Also see the [releases](https://github.com/superwall/Superwall-Android/releases) on GitHub.

## 2.12.1

## Fixes
- Fixes `device_attributes` missing enrichment fields such as `demandScore` and `demandTier` on a first launch. The attributes were read when the config fetch started, before enrichment had arrived. They're now read once enrichment arrives, or after waiting at most a second for it, as on iOS. `register` waits no longer than before.

## 2.12.0

## Enhancements
- Adds `SuperwallOptions.enableUserIdSeed`, which derives `user.seed` from the ID passed to `identify`, as on iOS. Users who are already identified keep their current seed.
- A `Date` passed to `setUserAttributes` is stored as an ISO 8601 string in UTC, and a URL (`java.net.URL`, `java.net.URI` or `android.net.Uri`) as a string, as on iOS. Other values that can't be represented as JSON, and numbers that aren't finite, are dropped.
- Adds Teleport, as on iOS 4.18.0. A paywall with a checkout page can send its Stripe purchases to that page in the user's browser, and the purchase finishes in the paywall when they come back, like a Google Play purchase: the paywall's after-purchase actions run and it dismisses if it's set to. If another paywall is on screen by then, the purchase is still credited and that paywall is left as it is. The checkout page returns the user through `yourscheme://superwall/return`, so the app needs its Superwall deep link scheme set up and must pass the link to `Superwall.handleDeepLink`. A return link leaves the paywall open and isn't tracked as `deepLink_open`. A teleport that was paid while the paywall or the app was closed is finished the next time the app comes to the foreground, for up to an hour after it opened.
- Adds the `teleport_return` event (`SuperwallEvent.TeleportReturn`), tracked when a return link brings the user back from a teleport. It carries a `reason`, such as `purchased` or `closed`, and the presented paywall's info when a paywall is presented.
- Paywall device variables now have the same names as on iOS: `platformWrapper`, `platformWrapperVersion`, `capabilitiesConfig`, `totalReviewRequests` and `activeEntitlementObjects` (the active entitlements in full), and `interfaceType` is added. `capabilities` is now a comma-separated string, as on iOS. The old names `platform_wrapper`, `platform_wrapper_version`, `capabilities_config`, `reviewRequestCount` and `activeEntitlementsObject` are deprecated and still sent until the next major release. Device variables with no value, such as `daysSinceLastPaywallView` before the first paywall view, are now left out instead of being sent as `null`.
- `trigger_fire` with no matching audience now reports each audience that didn't match as `unmatched_audience_<experimentId>`, as on iOS.
- `transaction_abandon` now gives audience filters every attribute of the abandoned product as `abandoned_product_<attribute>` (for example `abandoned_product_period` or `abandoned_product_trial_period_days`), as on iOS, so exit-offer audiences can filter on them. `transaction_complete` now sends `transaction_type` (`SUBSCRIPTION_START`, `FREE_TRIAL_START` or `NON_RECURRING_PRODUCT_PURCHASE`), and `transaction_fail` and `transaction_restore` send `source`.
- Adds `PaywallOptions.shouldShowWebRestorationAlert`, as on iOS. When web checkout is set up and a restore from a paywall succeeds without restoring what the paywall offers, the SDK asks whether to check for subscriptions on the web. Set it to `false` to turn that alert off.
- Paywalls now hear `restore_start`, `restore_complete`, `restore_fail`, `transaction_start`, `transaction_fail` and `transaction_restore`, as on iOS, so paywall actions bound to them run. A failed purchase and one waiting on approval both send `transaction_fail`.
- `subscriptionStatus_didChange` now sends `status`, as `ACTIVE`, `INACTIVE` or `UNKNOWN`, with the same key and values as iOS. `subscription_status` is still sent, with the same status in lower case (so an active status with no active entitlement is now `inactive` there too), but will be removed in a future release, so move dashboards and audience filters to `status`.
- The purchase failed, purchase pending and web restore alerts are now shown in the device's language.
- Adds `SuperwallOptions.maxConfigRetryCount`, the number of times the SDK retries fetching its configuration after a network failure, as on iOS. It defaults to 6. Lower it if you want `register`'s `onError` handler to be called sooner when the configuration can't be fetched.
- Tracks `stripeCheckout_start`, `stripeCheckout_submit`, `stripeCheckout_complete` and `stripeCheckout_fail` for a Stripe checkout embedded in a paywall, and `teleport_open` when a paywall sends the user to a web flow, as on iOS. They're available as `SuperwallEvent.StripeCheckoutStart`, `StripeCheckoutSubmit`, `StripeCheckoutComplete`, `StripeCheckoutFail` and `TeleportOpen`.
- A paywall's `paywall_open` now says how the paywall was presented, so the web checkouts and teleports it starts are attributed to that presentation, as on iOS.
- Adds `PaywallPresentationHandler.onWillDismiss` and `PaywallState.WillDismiss`, called when a paywall is about to be dismissed, as on iOS. If you `when` over `PaywallState` without an `else` branch, add a branch for `WillDismiss`.
- Presentation errors sent to `onError` and in `PaywallState.PresentationError` are now a `PaywallPresentationError` with the same `code` as on iOS (101 debugger presented, 102 paywall already presented, 103 no Activity, 104 no config, 105 subscription status timeout, 106 webview failed to load) and the `SWKPresentationError` domain, which some errors had as `SWPresentationError`. It's still a `RuntimeException` with the same message, so existing code keeps working.

## Fixes
- Fixes the SDK starting the WebView in a process that has no UI. When the app's process is started for a service, a broadcast, a job or a push, `configure` warmed up the WebView and, with a saved config, preloaded paywalls. The WebView's startup tasks then ran on the app's main thread, where they could cause an ANR, for paywalls that process could never show. Both now wait until the app has been in the foreground once.
- Fixes the paywall page never being told that the paywall closed. The SDK advertises `paywall_close` to the page but never sent it, so the page's close handling, such as ending a custom store checkout, never ran on Android. The page is now told `paywall_close` when the paywall is dismissed or the app goes to the background, as it is told `paywall_open` when it shows again.
- Fixes a paywall page that reloads itself while the paywall is on screen, for example with `location.reload()`, treating the paywall as not open. The page is now told `paywall_open` again once it is ready, as on iOS.
- A paywall that is presented and dismissed before its page has loaded no longer tells the page it opened when the page finishes loading.
- Fixes a paywall assignment counting as confirmed before the server had it. When the confirmation request failed, for example offline, the user was never counted in the experiment on the server, and the request was never sent again. An assignment is now confirmed only once the request succeeds, and is sent again the next time the paywall is shown. So `Superwall.getAssignments()` read straight after `confirmAllAssignments()` lists an assignment only once its confirmation has reached the server.
- Fixes users being given a different variant of an experiment each time the config was fetched or the app restarted, until their assignment was confirmed. The variant a user is first given is now kept, and saved across launches, as on iOS.
- Subscribed users with a config saved by an earlier launch now start from it straight away, whatever its `enableConfigRefresh` flag, and the SDK refreshes it in the background, as on iOS. They waited for the network, and offline had no config at all, so `register` couldn't show paywalls.
- Fixes a config fetched with `enableConfigRefresh` off not being saved, so a later slow or offline launch used an older config the dashboard had since replaced.
- Fixes the saved config not being used after its 1 second deadline (500 ms for subscribers) when the server didn't answer at all. The SDK waited for the request instead. Requests that set no timeout now also time out after 60 seconds, as on iOS; they waited indefinitely.
- When the config fails to load, the SDK no longer sends `device_attributes` without a config. A failed config is now also fetched again at the start of the next session and when a paywall is requested, and a retry that finds the config already loaded no longer fetches it again.
- Fixes events being lost when the app went to the background. The SDK sent its queued events only every 20 seconds or after a purchase, so events tracked shortly before the app was closed, `app_close` among them, could be lost when the process was frozen or killed. The queue is now sent when the app leaves the foreground, as on iOS. The screen-off trigger the queue was meant to have also never registered; it now does.
- Fixes a whole batch of up to 50 events being lost when one of them had a `NaN` or infinite number among its parameters, for example from a deep link like `myapp://open?x=NaN`. JSON can't hold such a number, so the batch couldn't be encoded and was dropped without a log. The number is now removed from the event's parameters, and if an event still can't be encoded, only that event is left out.
- Fixes `identify`, `reset` and `setUserAttributes` calls not taking effect while the SDK's config hadn't loaded. After an `identify`, the SDK waited for the config to work out the user's seed and assignments before handling any later identity call, so a second `identify`, a `reset` or new user attributes waited until the config arrived, and were never applied if it didn't. The SDK now waits for the config in the background and applies later calls straight away.
- Fixes a user who logged out, or switched to another user, before the config loaded being given the seed derived from the previous user's ID, along with an `appUserId` user attribute holding their alias. A seed derived from a user ID now applies only while that user is still logged in.
- Fixes a user identified while the config couldn't load keeping a random seed for good when user ID seeds are on. The SDK now remembers that the seed still waits for a config, and works it out once a config loads, in this launch or a later one.
- Fixes users getting a different `user.seed` on Android and iOS for the same user ID when the seed is derived from it, which put a user who signs in on both platforms in different audience buckets. The seed is now worked out as on iOS. Seeds already saved for existing users are kept.
- Fixes every user attribute being lost on the next launch after a `Date`, a URL or another value that can't be represented as JSON was set as an attribute. Attributes saved this way by an earlier version now load again, without that value. A `null` inside a list or map attribute is also kept when saved, instead of being dropped.
- Fixes a `$`-prefixed attribute set from a paywall overwriting, or deleting, the attribute with the same name without the `$`. Keys beginning with `$` are dropped, as on iOS.
- Fixes an extra `user_attributes` event with the in-between anonymous user when `identify` switches user, and another each time the seed was resolved without changing.
- An `email` attribute that isn't a valid email address is now sent as `null`, as on iOS, because checkout rejects it.
- User IDs are trimmed of the same whitespace characters as on iOS, so the same ID gives the same `appUserId` on both platforms.
- `appInstallDate` and the `applicationInstalledAt` attribute are now ISO 8601 in UTC with milliseconds (for example `2023-11-14T22:13:20.123Z`), as on iOS. They were in the device's time zone with no offset. `utcDateTime` now ends in `Z`.
- The `timezoneOffset` device variable now includes daylight saving time, and `preferredLocale`, `preferredLanguageCode` and `preferredRegionCode` are the user's preferred system locale, as on iOS. `preferredLocale` is written in the same form as `deviceLocale`, such as `zh-Hans_CN`.
- `appVersionPadded` and `sdkVersionPadded` now skip empty version components and only read ASCII digits, as on iOS.
- Fixes the config failing to load, so no paywalls showed, when it had something this version doesn't understand: a key the SDK doesn't know on a product's entitlement, a new presentation style, variant type, occurrence interval, computed property type, survey condition or back button setting, or one product, notification, survey, computed property or campaign that couldn't be read. As on iOS, an unknown value now falls back to a default (a presentation style to fullscreen, a variant type to treatment, an interval to no limit), and an item that can't be read is skipped while the rest of the config loads. Nulls and whole numbers written as decimals (`15000.0`) are also accepted where iOS accepts them.
- Fixes the config failing to load when preloading was turned off for some placements, which the backend sends as `{"event_name": ...}` objects.
- Fixes the dashboard's intro offer eligibility setting being ignored for Stripe and Paddle products. The SDK read a key the backend doesn't send, so it was always automatic.
- Fixes a product whose store this version doesn't know being offered as a custom store product. Only `CUSTOM` and `OTHER` products are custom store products now.
- Fixes a product listed more than once with different entitlements granting only the entitlements of its last listing. It now grants all of them, as on iOS.
- Fixes `Superwall.instance.entitlements.all` and the entitlements checked after a purchase keeping products and entitlements removed from the dashboard. Each config now replaces the product entitlements instead of adding to them.
- Fixes `preloadPaywalls(forPlacements:)` preloading the paywalls of audiences set never to preload, or whose filter doesn't match, and preloading the paywall on screen again. `preloadAllPaywalls()` no longer preloads the paywall on screen either.
- Fixes an occurrence limit in minutes with no number of minutes never applying. It now applies for all time, as on iOS.
- Fixes `PaywallInfo.localNotifications` listing notifications of a type the SDK can't schedule.
- Fixes paywall notifications replacing each other in the notification shade, and any other notification of the app posted with ID `0` and no tag. Each is now posted with its notification ID as the tag.
- Fixes a product with a `null` composite ID getting the ID `"null"` instead of its store product ID.
- Fixes `device.isFirstAppOpen` staying true until the next cold start. It now becomes false once the app first goes to the background, as on iOS.
- Fixes a `java.util.Date` placement parameter being dropped. Dates (`Date`, `java.time.Instant`, `ZonedDateTime`, `OffsetDateTime` and `LocalDateTime`) are now sent as ISO-8601 UTC strings such as `2023-11-14T22:13:20.123Z`, as on iOS, and `java.net.URL` as a string. A threeten `LocalDateTime` is now also sent as that string instead of epoch milliseconds.
- Fixes a `null` in a list being removed from placement parameters and user attributes, which moved the values after it up a place.
- Fixes a `null` inside a map being left out of placement parameters and user attributes when they're sent to Superwall, and out of the `user`, `device` and `params` variables given to a paywall. `mapOf("plan" to mapOf("trial" to null, "name" to "pro"))` was sent as `{"plan": {"name": "pro"}}` and is now sent as `{"plan": {"trial": null, "name": "pro"}}`, as on iOS. A parameter whose own value is `null` is still left out.
- Fixes a deep link query value that's a very long whole number, such as an id, losing digits. It now stays a string.
- Events now send `created_at` in UTC with a `Z`, as iOS does, instead of without a time zone.
- Fixes several differences from iOS in `deepLink_open`'s parameters. `pathExtension` is empty for a path with no extension (it was the whole last path segment) and when the extension contains a space, a trailing `/` no longer empties `lastPathComponent`, query values are percent-decoded and can contain `=`, empty names and values are skipped, and query parameters named `host`, `url` or `path` now take precedence over the link's own values. Numbers follow the same rules on both platforms: `1f`, `0x10` and `inf` stay strings, and whole numbers too big for an `Int` stay whole. A link `java.net.URI` can't parse, such as `myapp://` or one with a space, is now tracked instead of being dropped.
- `register` now rejects every placement named after an event the SDK sends, including `reset`, `config_refresh`, `identity_alias`, `device_attributes` and the `enrichment_*` events, and reports it to the handler's `onError`, as on iOS. It used to accept those names, and ignore a rejected one without telling the handler.
- The SDK's internal `error_thrown` and `cel_expression_result` events no longer reach `SuperwallDelegate.handleSuperwallEvent` or `Superwall.placements`.
- `shimmerView_complete` always sends `visible_duration`, as 0 when unknown, as on iOS.
- Fixes the paywall closing after any web checkout link was redeemed, including an invalid, expired or failed one, and closing even when `automaticallyDismiss` was off. As on iOS, only a code that restores every entitlement the paywall offers completes the restore and dismisses it; anything else keeps the paywall open with the restore failed alert. Opening the same link twice while the first was still being redeemed no longer redeems it twice.
- Fixes a successful web redemption starting a Google Play restore on the paywall.
- Fixes custom products never offering a free trial to users who had never bought anything, and paywalls getting an empty `device.customerInfo` for them. A user with no purchases was treated as if their purchases hadn't loaded yet.
- Fixes `Superwall.instance.entitlements.active`, and the `activeEntitlements` device attribute used by audience filters, keeping entitlements that a later active status no longer included, such as after a downgrade or a refund, until the status became inactive.
- `SubscriptionStatus.isActive` is now `false` for an active status whose entitlements are all inactive, as on iOS.
- `SuperwallDelegate.subscriptionStatusDidChange` and `subscriptionStatus_didChange` no longer fire when only an entitlement's dates or renewal state change, such as on each renewal. They now fire when the entitlements, or whether each is active, change, as on iOS. `Entitlement.isDistinct` is deprecated.
- `Entitlement.isRevoked` now reports whether the entitlement's latest subscription was revoked. It was always `null`.
- When the same entitlement comes from several places, such as Google Play and the web, the SDK now keeps the same record as iOS: one with a latest product or granted in Superwall, then lifetime, then not revoked, then the latest expiry, then known renewal and state, then not in a grace period. Previously the dates, store and renewal details shown could come from a different record. `CustomerInfo` entitlements are now sorted by identifier, and a transaction the device and the web both have is taken from the device, as on iOS.
- Fixes a failed restore showing a "No Subscription Found" prompt to check on the web instead of the `restoreFailed` alert when web checkout was on, and offering the web when no restore page was set. A failed restore now always shows `restoreFailed`.
- A restore the app starts with `Superwall.instance.restorePurchases()` now tracks `transaction_restore` when it succeeds, as on iOS.
- The "Waiting for Approval" alert now also shows for a purchase the app started, as on iOS.
- Restores now run one at a time, so tapping restore twice no longer restores twice and shows two alerts.
- Fixes custom and test mode products failing to load on a paywall with a `NullPointerException` when their currency code isn't upper case. The products endpoint sends `"usd"`. Codes are now upper-cased, and an invalid or empty code formats prices as USD instead of throwing.
- Prices now show as many decimal places as their currency has, as Google Play's own `formattedPrice` does, instead of as many as the device's local currency. A Japanese device showed $1.99 as `$2`, an American one ¥12 as `¥12.00`, and KWD, BHD and other 3-decimal currencies were shown with 2 decimal places.
- Google Play prices keep every decimal place. They were cut to 2, so a BHD 12.345 price read `BHD12.340` and `rawPrice` was `12.34`. `rawPrice` and `rawTrialPeriodPrice` no longer have trailing zeros (`10` rather than `10.00`), as on iOS.
- The computed prices (`dailyPrice`, `weeklyPrice`, `monthlyPrice`, `yearlyPrice` and the `trialPeriod…Price` ones) are now worked out exactly and rounded down once, as on iOS. They could be a cent or more too high, such as a $199.99 weekly product's yearly price showing $10,399.51 instead of $10,399.48.
- Fixes paid trials on custom and test mode products showing as free. `trialPeriodPrice` and the per-period trial prices now come from the product's trial price.
- A free base plan with no offer is no longer treated as a free trial in `trialPeriodDays`, `trialPeriodText` and the other trial variables, and no longer hides a paid introductory offer's length.
- `trialPeriodEndDate` uses the device locale's date format (`Dec 7, 2026`, `07.12.2026`) instead of `Dec 07, 2026` in every locale, as on iOS.
- A custom or test mode product's `localizedPeriod` is now in the device's language, rather than always English. The trial day, week, month and year counts come straight from the product's trial days, as on iOS, so a 360-day trial is 360 days rather than a year. Negative trial days count as no trial.
- A 30-day or 360-day period stays 30 or 360 days instead of becoming a month or a year, matching iOS and its prices: a 30-day product's `monthlyPrice` was its 30-day price. `periodly` for a period in days now reads `daily` instead of `dayly`.
- Fixes a crash with `ArithmeticException` for a custom or test mode product whose `period_count` is 0. Its computed prices show `n/a`.
- Product variables now include `billingPlanType` (empty) and `isBillingPlanAvailable` (`false`), so a paywall shared with iOS reads a value for them.
- Fixes audience filters on the minutes or hours since a placement, such as "hours since `paywall_decline` > 48", never matching. They read the minutes past the hour (0 to 59) or the hours past the day (0 to 23) instead of the time since the placement. Months and years since a placement are now whole months and years since it, as on iOS, rather than the difference between calendar months or years, so a placement in December was a year ago in January.
- Fixes audience filters that call `device.yearsSince("…")` never matching. The function wasn't available.
- Fixes audience filters on the time since a placement that never happened, such as "days since `paywall_decline` < 3", matching. The time since it was 0; it's now unknown, so the filter doesn't match, as on iOS.
- Fixes audience filters on the time since a placement reading zero when they're checked for that same placement. They now measure from the time before it, as on iOS.
- Fixes audience filters comparing text that contains a `$`, such as a price of `$5.99`, against user attributes or placement parameters. Every `$` was removed from the value first.
- Fixes audience filters treating negative whole numbers outside the 32-bit range, such as a `Long` user attribute or placement parameter of `-5L`, as huge positive numbers.
- Placement counts in audience filters, such as `device.placementsInDay_<name>`, are now the number of times the placement happened, as `device.placementsInDay("<name>")` already was. They were the days since it, under a key without the underscore.
- Audience filters no longer count paywall preloading and loading events, and they're no longer saved on the device, as on iOS.
- `PassableValue.IntValue` now holds a `Long`. Code constructing it with an `Int` still compiles; code reading `value` as an `Int` needs `.toInt()`. `ComputedPropertyRequestType.calendarComponent` and `dateComponent` are deprecated and no longer used.
- Fixes requests that can never succeed, such as those with an invalid API key or a response the SDK can't read, being retried for up to a minute, and the configuration fetch for several minutes, before failing. Only server errors, timeouts, rate limits and connection failures are retried now, as on iOS. Failed requests now report their HTTP status code.
- Fixes a cancelled request, such as the configuration request abandoned at its deadline, holding its connection and a thread until the server answered or the socket timed out. Cancelling a request now disconnects it.
- Fixes user and device IDs containing characters such as `#`, `?`, `%`, spaces or non-ASCII letters changing the request they were sent in. For example, web entitlements for the user `a#b` were fetched for the user `a`. IDs are now percent-encoded as on iOS.
- A configuration that failed to load is now also fetched again when the app returns to the foreground, and `register` waits for that fetch instead of failing straight away, as on iOS.
- Fixes the `X-Current-Time` request header using the device's time zone without saying which. It's now sent in UTC.
- Fixes paywall requests being sent without the API key in their `Authorization` header.
- The `X-Device-Locale` header and paywall locale now use the same form as iOS, such as `zh-Hans_CN` rather than `zh_CN_#Hans`, and `he` and `id` rather than the old codes `iw` and `in`, so paywalls localized for a locale with a script, or for Hebrew or Indonesian, are found. An empty `SuperwallOptions.localeIdentifier` now means the device's locale.
- Release candidate builds now send enrichment and web entitlement requests to the production hosts, as on iOS. A custom network environment's scheme and port are now used.
- Fixes a deep link opened from a paywall leaving the paywall on top of the screen the link opened. The paywall now closes, as on iOS, with a declined result. A web checkout redemption link still leaves it open, and so does a link no installed app can open.
- Fixes a paywall that asked for a permission Android doesn't have, such as App Tracking Transparency, waiting forever. The SDK now answers `unsupported` right away, so the paywall runs what it does when the permission isn't granted.
- Fixes links from a paywall that contain spaces, quotes or other characters a URL can't hold being ignored. They're now encoded and opened, as on iOS. An internationalized host keeps the domain it names: `faß.de` opens `xn--fa-hia.de`, not `fass.de`.
- Fixes whole numbers a paywall sends, in user attributes, custom callback variables and custom placement params, reaching the app as decimals (`30.0` instead of `30`).
- Fixes a user attribute a paywall clears being saved as an empty string instead of removed, and one malformed attribute dropping every other attribute in the same update.
- Fixes `null`s inside lists and maps in user attributes or placement params being left out of what a paywall receives, which shifted the positions of the remaining items in a list.
- Fixes paywall messages with a missing or malformed value, such as a `null` link or an unknown notification type, being acted on with a placeholder value. They're now ignored, as on iOS. A notification with a fractional delay is now scheduled instead of being skipped.
- An external store review a paywall asks for now counts toward the review request count and tracks `review_requested`, as on iOS.
- Opening web checkout from a paywall no longer calls `SuperwallDelegate.paywallWillOpenURL`, as on iOS.
- Identifiers set with `Superwall.instance.setIntegrationAttributes` are now also saved as user attributes under the same names (`appsflyerId`, `firebaseAppInstanceId`, `mixpanelDistinctId` and so on), which is where Superwall's integrations read them when forwarding a purchase. Until now they were only sent in an `integration_attributes` event, so an integration that needs one, such as AppsFlyer, skipped the purchase unless the app also set it with `setUserAttributes`. An identifier left out of a later call is cleared. `meta`, `amplitude`, `mixpanel`, `googleAds` and `custom` are not copied.
- Fixes a paywall staying behind as a blank screen after a purchase in web checkout. The SDK closes the paywall when the purchase is redeemed, while the checkout tab is still open over it, and in that case it cleaned the paywall up without finishing its activity. The paywall also stayed counted as presented, so later placements didn't present and `Superwall.instance.dismiss()` never returned.
- Fixes a gated feature unlocking without a purchase when an implicit placement such as `transaction_abandon` showed a non-gated paywall in place of a gated one and the user closed it. The paywall that replaces another now keeps the replaced paywall's gating, as on iOS.
- Fixes paywalls failing with a subscription status timeout (error 105) when config took a few seconds to load. The 5 second wait for the subscription status now starts once config has loaded, as on iOS.
- Config that fails to load now fails the presentation with error 104 as soon as the fetch fails, instead of after a 5 second wait reported as a subscription status timeout.
- A paywall request that is still waiting for config after 10 seconds now fails with the `no_config` error (104). Previously the wait could last up to 12 seconds when the subscription status was also slow to arrive.
- A subscription status timeout is now tracked once, with the reason `subscriptionStatus_timeout` as on iOS, instead of twice with the reason `subscription_status_timeout`.
- `register` and `getPaywall` with the name of a standard Superwall event now report an error to the handler or result, as on iOS, instead of doing nothing.
- Implicit placements that show a paywall in place of another (`transaction_abandon`, `transaction_fail`, `paywall_decline`, `custom_placement`, `survey_response`) now confirm holdout and paywall assignments and track `trigger_fire`, as on iOS.
- `trigger_fire` is no longer tracked with a `paywall` result when there's no Activity to show the paywall on.
- While the paywall debugger is open, `getPaywall`, `getPresentationResult` and implicit placements no longer fail. Only `register` is blocked, as on iOS.
- When the Android System WebView is disabled, the register handler now gets `onError`, instead of no callback. A Google Play Billing error while loading a paywall is now reported as `no_paywall_view_controller`, not a subscription status timeout.
- A paywall shown by `transaction_abandon`, `transaction_fail`, `paywall_decline` or `custom_placement` can no longer be replaced by another exit offer, and `session_start`, `app_launch` and other standard events no longer try to show a paywall while one is on screen, as on iOS.
- Fixes trial reminders and other paywall notifications never arriving when the user hadn't granted the notification permission at purchase, even if they granted it later. They are now scheduled whatever the answer, and the notification worker checks the permission when they fire, as it already did. A permission prompt left unanswered when the paywall closed no longer drops them either.
- Fixes the notification permission prompt being skipped for a user who had denied it once, the one case where Android still allows asking again. The SDK now always asks, and Android answers "denied" without a prompt after a permanent denial.

## 2.11.0

## Enhancements
- Paywalls can now read `device.customerInfo`, the user's subscriptions, non-subscription purchases and entitlements, as on iOS. The keys are camelCase, matching the iOS SDK.
- Each Play Store product's variables now include `isSubscribed`, whether the user has an active purchase of that product (for example `products.primary.isSubscribed`). A purchase counts for a product with the same subscription ID, and the same base plan when both name one. A purchase still waiting on payment doesn't count. When a product is overridden, `isSubscribed` is for the product that replaced it.

## Fixes
- Fixes an in-window Fullscreen paywall leaving a strip of the host app showing across the top 5% of the screen, over the top of the paywall, when the host renders into a surface behind its window, as Unity does. Reproduced on a Galaxy S20 with Android 13 and a Galaxy Tab S8 with Android 14, and reported on Samsung tablets with Android 10 and 11; rotating the device cleared it. The paywall's window is now laid out again when the Fullscreen or Push enter animation finishes.
- Logs no longer include the variables sent to a paywall, such as user attributes, or the scripts that carry them. They reached `SuperwallDelegate.handleLog` at the debug level. The logs now give only their size.
- Fixes the paywall's background ignoring `Superwall.setInterfaceStyle`. The page followed the overridden style, but the area the SDK paints around it, such as the strip behind the navigation bar, the window background and the loading shimmer, used the color for the system's light or dark mode. It now uses the paywall's light or dark background color for the overridden style, including on a paywall preloaded before the style was set. The status bar icons now also follow the background color in use, instead of always the light one.
- Fixes a paywall receiving no product variables, and no free trial, for a Play Store product whose identifier on the paywall has no offer part (for example `pro_yearly:yearly` rather than `pro_yearly:yearly:sw-auto`). The product loaded and could be purchased, but its price and trial were missing from the paywall. Reported for a paywall built with the Superwall framework in test mode.
- Fixes a subscription that expired or was refunded or revoked while the app was in the background staying active when the SDK's config had failed to load. With an active purchase at launch and no config, the SDK's first read of Google Play purchases never finished, and since 2.10.2 every recheck on return to the foreground waited for it. The foreground recheck no longer waits. This applies when the SDK manages purchases (no `PurchaseController`).

## 2.10.2

## Fixes
- Fixes a paywall the app showed right after the same paywall closed being taken off the screen when the closed one finished tearing down.
- Fixes a crash with `DeadObjectException` at startup when Google Play's install referrer service died just as the SDK connected to it. The SDK read the referrer in the connection callback, where nothing caught the failure, and didn't use the result. The referrer is now only read where it is needed, for web checkout redemption and install attribution, with error handling.
- Fixes a paywall that failed to load being reloaded without limit. The limit of three reloads was reset each time a page finished loading, which a failed page also does, so on some devices a paywall that couldn't be reached was reloaded thousands of times in the background, and a paywall on screen could reload in a loop with close and Back not responding. A paywall is now reloaded at most three times per load, after waiting 0.5, 1 and 2 seconds.
- A failed request for a font, image, script or other asset that is not part of the paywall runtime, or that fails once the paywall is ready, no longer reloads the paywall. Since 2.8.2 any failed request whose URL contained `runtime` was treated as the whole page failing. Now the page counts as failed only when its own request fails, or when one of the paywall runtime's scripts (a `.js` or `.mjs` file under `superwalleditor.com/runtime`) fails before the paywall has reported that it is ready.
- Fixes a subscription that expired or was refunded or revoked while the app was in the background staying active until the app was restarted. When the SDK manages purchases (no `PurchaseController`), it now rechecks Google Play purchases each time the app returns to the foreground. Web entitlements are also refreshed on return to the foreground when the last check is older than the configured interval.

## 2.10.1

## Fixes
- Fixes a paywall saved again under the same identifier as the one on screen, after that one was removed or replaced, being treated as the paywall on screen. It could then survive a cache reset that should have cleared it.
- Fixes test mode leaving out entitlements bought during the session when the tester had also chosen an active entitlement in the test mode modal.
- Keeps paywall content clear of side navigation bars in landscape by applying horizontal system-bar insets to drawer, modal and fullscreen presentations. Insets update when the device rotates back to portrait.
- Fixes a `:sw-none` product being bought with a free trial when its base plan had a trial offer. The paywall showed the full price, but the SDK's purchase flow picked the longest trial, as it does for `:sw-auto`. This affected apps without a `PurchaseController` since 2.7.0. One-time products with `:sw-none` were also bought with a discount offer when their purchase option had one. If you use a `PurchaseController`, a `null` `offerId` means the base plan with no offer; don't pick a trial or other offer yourself.

## 2.10.0

## Breaking changes
- The constructors of SDK-internal classes are now `internal`, because `Superwall.configure` builds them: `AutomaticPurchaseController`, `TransactionManager`, `StoreManager`, `DeviceHelper`, `IdentityManager`, `LocalStorage`, `AppSessionManager`, `PaywallRequestManager`, `DeepLinkRouter`, `DebugManager`, `DebugView`, `TestMode` and `SWWebView`. The public overload of `SurveyManager.presentSurveyIfAvailable` is removed, and `ApiFactory.track` no longer has a default body. None of these were documented API; configure the SDK with `Superwall.configure` and use `Superwall.instance`.

## Enhancements
- Adds `LogScope.billing` for the SDK's Google Play Billing logs. `LogScope.storeKitManager` is deprecated; setting it in `SuperwallOptions.logging.scopes` still enables the billing logs.

## Fixes
- Fixes purchases of custom store products from a paywall doing nothing. The paywall was never told the custom products' ids, so its `purchase` message had no product identifier and the SDK dropped it. Custom products are now sent to the paywall with their product identifier, and a `purchase` message without an identifier is resolved from the product's name on the paywall. A paywall message the SDK can't parse no longer drops the other messages sent with it.
- Fixes the entitlements of a custom store product purchase (`StoreProduct.isCustomProduct`) not reaching the app until its next launch. After a successful custom purchase the SDK now asks Superwall for the user's entitlements in the background, as it already does after a Google Play purchase, so the entitlements your server reported for the purchase are picked up. It doesn't delay the purchase result or the paywall's dismissal. A background entitlements request whose user changed while it was in flight, after `identify` or `reset`, is now discarded instead of being applied to the new user.
- Fixes transaction events for custom store products (`StoreProduct.isCustomProduct`) reporting `store: "PLAY_STORE"`. They now report `CUSTOM`, so analytics no longer count purchases made through your own checkout as Google Play revenue.
- Fixes no paywall opening for the rest of the session, with every `register()` failing with "Paywall Already Presented", after the paywall activity was finished while it was in the background. This happened when the app's task was cleared while the paywall was stopped, for example by opening a `singleTask` root activity from a deep link or notification. The paywall is now dismissed when its activity is finished in the background, and the handler gets `onDismiss`.
- Fixes a misleading `Error Evaluating JS` error log, with `java.lang.Exception: null`, after every message the SDK posts to a paywall, such as a custom callback's result. Android reports a script's return value, and these scripts return nothing, so the log appeared even when the message was delivered. It is no longer logged in that case.
- Fixes observer-mode purchases going untracked when `SuperwallOptions.shouldObservePurchases` is on and only one purchase is in progress. A completed purchase now tracks `transaction_complete` and refreshes the receipt, and a cancelled one tracks `transaction_abandon`; before, both were dropped with an error log. Observer-mode charts can show more transactions after this release.
- Fixes observer-mode tracking stopping for the rest of the session when `SuperwallOptions.shouldObservePurchases` is on and Play reported a cancelled or failed purchase while no purchase was being observed. The purchase listener crashed on it; such results are now ignored.
- Fixes trial reminders and other paywall notifications never being scheduled for a paywall embedded in the app's own Activity, such as one shown with `PaywallComposable`. Notifications were only scheduled when the paywall was shown in a `SuperwallPaywallActivity` or in-window; the SDK now asks the embedding Activity for the notification permission and schedules them there.
- Fixes preloaded paywalls continuing to animate while off screen. A cached paywall's webview reported its page as visible, so its animations (Lottie, CSS, `requestAnimationFrame`) kept running unseen on the renderer thread every webview in the app shares, slowing the paywall on screen and the host app. A paywall is now paused once it has loaded while off screen, and resumed when it is presented.
- Fixes `CustomerInfo` and entitlements naming the first configured base plan, with an expiry based on that plan's period, when a Google Play subscription has several base plans. The SDK now saves the product that was bought against its purchase token. When it can't know the plan, such as after a reinstall or for a purchase made before this fix, `productId` and `latestProductId` are the Play subscription ID and the expiry dates are `null`. Those users keep their access, and a plan that was recorded now also decides which entitlements the purchase unlocks.

## Deprecations
- Deprecates `LogScope.storeKitManager` in favour of `LogScope.billing`. Billing logs are now reported with the scope `billing`, so a `SuperwallDelegate.handleLog` implementation that matches the scope string `"storeKitManager"` should match `"billing"` instead.
- Deprecates the unused iOS-port types `com.superwall.sdk.billing.StoreProductType`, `StoreKit`, `StoreKitManagerInterface`, `ProductPurchaser`, `TransactionRestorer`, `Purchasing` and `TransactionVerifierFactory`. They will be removed in a future release. `GetProductsResponse` is unchanged.


## 2.9.0

## Enhancements
- Adds install attribution matching. If the app has performance marketing integrations set up on the Superwall dashboard, the SDK matches the install to the ad click that led to it and tracks an `attribution_match` event. The resulting `acquisition_*` attributes are added to user attributes, so they can be used as breakdowns and filters in charts and audiences, and they carry over to new users after `identify` or `reset`. The match runs once per install, within 7 days of install, only when the dashboard has turned it on for the app, and never blocks startup. It uses the Play install referrer's click id when present. It is skipped while `eventTrackingBehavior` is `NONE` and runs if tracking is turned back on. On the first launch, a paywall whose audiences use `acquisition_*` attributes waits up to 2 seconds for a match that's still running.
- Adds best-effort public IPv4 and IPv6 device attributes for apps using the Superwall MMP, and the IPv4 attribute for apps that set an AppsFlyer ID. Apps that use the MMP or set an AppsFlyer ID should declare IP address collection in their Play Console data safety form.
- Adds `SuperwallOptions.adConsent` and `Superwall.instance.adConsent` for reporting the user's ad measurement consent (`AdConsent.Custom(adUserData, adPersonalization)`, each an `AdConsentStatus` of `Granted` or `Denied`). It is sent as the `adUserDataConsent` and `adPersonalizationConsent` device attributes and forwarded with the conversions Superwall uploads to Google Ads and Meta. While `adConsent` is `AdConsent.Unspecified`, the default, the SDK uses the consent stored by an IAB TCF consent banner when GDPR applies, and otherwise defaults to granted; apps with users in the EEA, UK or Switzerland that don't use a TCF banner should set it from their consent flow. Where the values came from is reported in the new `adConsentSource` device attribute (`developer`, `tcf` or `default`). Both are reported as denied when `eventTrackingBehavior` is `NONE`.
- Adds subscription replacement. When a paywall's Purchase action is set to replace an existing subscription, the purchase upgrades, downgrades or switches the user's active Google Play subscription that shares an entitlement with the new product, instead of buying a second one. The replacement mode (store default, charge the prorated difference now, or charge the full price now) maps to Google Play's `SubscriptionUpdateParams`. Users without such a subscription make a normal purchase.
- Adds `PurchaseController.purchase(activity, product, basePlanId, offerId, replacement)`. Its `ProductReplacement` carries the mode and the old product's ID and purchase token, so a custom `PurchaseController` can perform the replacement. The default implementation ignores it and calls the existing `purchase` method.
- Adds `Superwall.instance.setPushToken(token)` to register the device's Firebase Cloud Messaging token with Superwall, so Superwall can send it push notifications. Call it from your `FirebaseMessagingService.onNewToken` and with `FirebaseMessaging.getInstance().token` at startup, after `Superwall.configure`: `Superwall.instance` throws before it, so if `onNewToken` can run before your app configures Superwall, keep the token and pass it in once you have. It's safe to call on every launch: an unchanged token is only sent again once a day. The SDK has no Firebase dependency and doesn't request notification permission itself. Along with the token, Superwall receives whether the app can post notifications, which is checked again whenever the app comes to the foreground. The token only travels to Superwall's servers: it doesn't appear in `SuperwallDelegate.handleSuperwallEvent`, `SuperwallDelegate.handleLog`, user attributes or audience filters. Nothing is sent until Superwall notifications are turned on for your app, and nothing is sent while `eventTrackingBehavior` is `NONE`.
- Adds `Superwall.instance.optOutOfNotifications()` and `optInToNotifications()` to stop and resume Superwall push notifications for the device. The choice is remembered across launches, `reset()` and `identify(userId)`.
- Adds `Superwall.instance.handleNotificationOpen(intent)` and `handleNotificationOpen(data)` to measure opens of the notifications Superwall sends. Call them only when the user taps a notification, never from `onMessageReceived` for a delivery, which would count deliveries as opens. Pass the intent that opened your activity from the tap, or the tapped notification's data map; notifications Superwall didn't send are ignored. The intent works as is for notifications FCM displays itself, whose tap intent carries the data keys as extras; if your app builds the notification in `onMessageReceived`, copy the `sw` data value into the extras of the tap `PendingIntent`.

## Fixes
- Fix a failed `/events` request logging every queued event's parameters to `SuperwallDelegate.handleLog`. It now logs the event count and names only. A cache entry that can't be decoded no longer logs its stored contents either.
- Fix web checkout codes passed through the Play install referrer never being redeemed. A code is now redeemed once, on the first launch after install.
- Fixes a band of the host window showing beside the display cutout around a Fullscreen, Push or no-animation paywall shown with `PresentationHost.IN_WINDOW`. The in-window host padded the paywall for the cutout as well as the system bars; it now pads for the system bars only, as `SuperwallPaywallActivity` does, and the paywall clears the cutout with its CSS safe-area insets.
- Fixes paywalls not running post-purchase actions (e.g. navigating to a thank-you page) after a one-time product purchase, because `transaction_complete` was only sent to the paywall for subscriptions.
- Fixes `getProducts()` (and other network-backed suspend APIs) not being main-safe: network requests now always run on `Dispatchers.IO`, so the `/products` fallback no longer fails with `NetworkOnMainThreadException` when called from the main thread.
- Fixes `reset()` and switching users deleting every top-level file in the host app's cache directory. Reset now only clears Superwall's own user-scoped storage.
- Fixes the previous user's experiment assignments, paywall view counts, customer info, transaction history and survey assignment carrying over to the next user after `reset()` or `identify()` with a different user. The cached config and enrichment are kept.
- Fixes storage writes not being atomic: a process kill mid-write could empty a stored value (e.g. the user's alias or seed). Writes now go through `AtomicFile`, and the in-memory cache is thread-safe.
- Fixes config retries waiting forever on devices connected over Ethernet, a VPN or any network other than Wi-Fi or cellular. Any network with internet access now counts, and the wait is capped at 30 seconds.
- Fixes one product ID that Google Play doesn't return (e.g. not live yet) making every later product load fail until the app was restarted. Missing products are left out of the result and asked for again after 5 minutes.
- Fixes renewing subscribers being reported with an `EXPIRED` `latestSubscriptionState` and a wrong expiry date (the first period's end) after their first renewal. Google Play doesn't give the client an expiry date, grace period or account hold, so the device no longer guesses them: a purchased subscription is `SUBSCRIBED`, and a pending purchase is no longer reported as revoked or in a grace period.
- Fixes observer mode dropping successful purchases and, after a cancelled or failed purchase it wasn't tracking, ignoring every later purchase. Each observed purchase is handled once, whether it's reported by Google Play or through `Superwall.instance.observe`.
- Fixes a failed Google Play read (e.g. billing still connecting at launch) being treated as "no purchases": stored receipts and customer info are no longer overwritten, and `latestSubscriptionState` is no longer set to `EXPIRED`. Play subscribers stay active through a failed read for up to one subscription period after Play last confirmed their purchase.
- After `reset()` or switching users, the new user's purchase history and device customer info are rebuilt from Google Play straight away instead of staying empty until the next purchase or restore.
- Fixes the SDK connecting two Google Play billing clients when no `PurchaseController` is set, which processed every purchase twice. `AutomaticPurchaseController` now uses the SDK's single billing connection.
- Fixes a blank screen when the app's process is recreated with a paywall on top and Superwall is configured after `Application.onCreate`. The paywall activity now closes.
- Fixes `PaywallComposable` not loading a new paywall when its `placement` changes, and crashing when it isn't hosted in an `Activity`.
- The restore-failed alert and `PaywallComposable`'s default error are now localized. Text you set on `PaywallOptions.restoreFailed` is shown as is.

## Deprecations
- Deprecates `PaywallOptions.useCachedTemplates`. It has no effect: on-device caching is configured per paywall in the Superwall dashboard. It will be removed in the next major version.

## Breaking changes
- `AutomaticPurchaseController`'s constructor now takes the SDK's `Billing` instead of a `Context` and a billing client factory. Apps that don't construct it themselves are unaffected.


## 2.8.8

## Enhancements
- Adds `AIRBRIDGE_ID` as an `AttributionProvider` (`airbridgeId`), for the Airbridge Device ID from `Airbridge.fetchDeviceUUID`.

## 2.8.7

## Fixes
- Fix prioritized preloading having no effect. The first preload batch contained every paywall the device was assigned to instead of only the prioritized campaign's paywalls, so those paywalls loaded alongside everything else at launch. The first batch now holds only the prioritized campaign's paywalls, and the batch that follows holds only the rest.

## 2.8.6

## Enhancements
- Adds `PaywallOptions.presentationHost`. Set it to `PresentationHost.IN_WINDOW` to show paywalls as an overlay in the presenting activity's own window instead of launching `SuperwallPaywallActivity`. Fullscreen, Drawer, Modal, Popup and Push styles, back handling, surveys, trial reminder notifications, permission requests and web checkout all work in this mode. It is meant for hosts that stop running while another activity covers them, such as Unity games, where a purchase controller written in the game's code could otherwise never answer. The default stays `PresentationHost.ACTIVITY`.

## 2.8.5

## Enhancements
- Adds the Customer Center, a self-service screen where users can view and restore their purchases, cancel or change a Google Play subscription, request a refund, manage a web subscription and contact support. Present it with `Superwall.instance.presentCustomerCenter()`, dismiss it with `Superwall.instance.dismissCustomerCenter()`, and configure it with `SuperwallOptions.customerCenter`.
- Adds `CustomerCenterDelegate` and the `customerCenter_open`, `customerCenter_close`, `customerCenter_action`, `customerCenter_surveyResponse` and `customerCenter_refundRequest` events.

## Fixes
- Fix subscribers with an unexpired subscription being reported as inactive when Google Play fails to answer a purchase query, for example when the billing client isn't ready at launch. A query that succeeds and reports no purchases still deactivates straight away.
- Fix subscribers being reported as inactive when Google Play returns an active purchase whose product no longer maps to an entitlement in config. A lost mapping is no longer treated as the subscription ending.
- Fix purchases being refunded by Google Play for not being acknowledged when they did not complete through the billing flow callback, for example a pending purchase that settled while the app was closed, the app being killed mid-purchase, or a Play Store promo code. The `AutomaticPurchaseController` now acknowledges any unacknowledged purchase whenever it syncs the subscription status, including on launch, and retries acknowledgements that fail.
- Fix `register()` never calling its handler, and every later placement stalling behind it, when a Google Play product query at launch was dropped. A request that found the billing client disconnected between being queued and running was discarded without a callback, leaving its products loading forever. Such requests are now re-queued until the client reconnects, a product query that Google Play never answers times out after 15 seconds, a disconnect with queued requests reconnects, and a second `startConnection` is no longer issued while one is in flight.
- A paywall whose webview can't load, because every URL and retry has been used up or `paywalls.timeoutAfter` passed, is now dismissed as declined with the `webViewFailedToLoad` close reason, matching iOS. The register handler gets `onDismiss` and then the feature block for a non-gated placement, or `onError` for a gated one. Previously the paywall stayed on screen, and with `timeoutAfter` set the handler received `onPresent` followed by a bare `onError` while the paywall was still showing. A paywall that fails to load off-screen, for example during preload, reloads the next time it is presented.

## 2.8.4

## Fixes
- Fix bug where experiment ID would be stale among paywalls sharing experiments
- Fix `presentation_id` changing mid-presentation when `getPaywall()` is called for a paywall that is already on screen. The id now rotates when a cached paywall is presented again, so every event between one `paywall_open` and the next carries the same id.
- Fix trial reminder notifications being scheduled after a paywall purchase that did not start a free trial (for example a user who already used their trial and was charged immediately). Reminders are now only scheduled when a trial actually started, and the paywall receives the `freeTrial_start` message for every started trial, even when it has no trial reminders configured.


## 2.8.3

## Fixes
- Web purchase redemption now exposes the full checkout product in `didRedeemLink`, tracks `freeTrial_start` once per code, and schedules the active paywall's trial reminders from the checkout timestamp. Notification permission waits no longer block access or drop a late grant; ambiguous or already-elapsed reminders are skipped.
- Fix multi-page paywalls only reporting the entry page view. `paywall_open` now waits for an in-flight `template_variables` send, so the runtime does not treat a late template payload as a fresh load and drop later `page_view`s.
- Fix an active paywall not being reopened after its webview process crashes and is recreated. Recovery cancels template work for the old document and sends the open after the replacement loads, only if the same presentation is still active.
- Fix prices not showing when product/offers are fetched from cache
- Fix video loading and playing in the background on preloaded paywalls
- Fix a JSON null in placement parameters or user attributes reaching audience filters as the text `"null"`, so a filter checking whether a field is null never matched.

## 2.8.2

## Enhancements
- Significantly improves paywall loading times, reducing memory and CPU footprint when preloading
- Implicit placements that map to no campaign (e.g. `app_launch`, `session_start`) no longer occupy the presentation queue ahead of `register()` calls while waiting for entitlements.
- Config refreshes now diff paywalls by cache key and only evict changed ones from the request cache, so unchanged preloaded paywalls stay warm across refreshes.
- The loading shimmer no longer forces a software layer
- Logs are now delivered on a dedicated background thread

## Fixes
- The popup presentation style's entrance animation no longer stretches to the paywall's configured loading delay, and the delay no longer postpones hiding the spinner after a purchase completes.
- `paywall_resourceLoad_fail` events now report the failing resource's URL.
- A `SuperwallDelegate.handleLog` implementation that throws no longer propagates the exception into whatever SDK code produced the log.

## Potentially Breaking Changes
- `SuperwallDelegate.handleLog` is now always called on a background thread. It could previously be called on any thread, including main, so implementations that touch UI directly must now dispatch to the main thread themselves.

## 2.8.1

## Fixes
- Paywalls with translations now render in the user's language on first paint instead of briefly showing the default language. 
- Paywall analytics events (`paywall_open`, `paywall_page_view`, `paywall_close`, etc.) now include a `presentation_id`, a unique identifier minted for each paywall presentation. Adds the previously-missing `close_reason`, `cache_key`, and `build_id` fields to these events, matching the data already sent by the iOS SDK.

## 2.8.0

## Enhancements
- ⚠️  Updates Google Play Billing Library from 8.0.0 to 9.1.0. See the [Play Billing Library 9 migration guide](https://developer.android.com/google/play/billing/migrate-gpblv9) for the full list of changes. ⚠️
- Adds support for custom store products. Products configured on a custom store in the Superwall dashboard (e.g. Stripe or your own payment backend) can now be attached to paywalls: their metadata (price, subscription period, trial) is fetched from the Superwall API instead of Google Play and templated into the paywall like any other product. Purchases are routed through your `PurchaseController`, bypassing Google Play Billing entirely — check `product.isCustomProduct` to fulfill them via your own payment flow, and grant their entitlements with `Superwall.instance.setSubscriptionStatus(...)` on success. Requires configuring the SDK with a `PurchaseController`.
- Adds a unified `PurchaseController.purchase(activity, product: StoreProduct, basePlanId, offerId)` method that handles both Google Play and custom store products. For Play products, the underlying `ProductDetails` are available via `product.rawStoreProduct`.
- Custom purchases produce full transaction analytics (`transaction_start`/`transaction_complete`, `subscriptionStart`/`freeTrialStart`) with an SDK-generated transaction identifier exposed as `StoreProduct.customTransactionId`, and free-trial eligibility for custom products is derived from the customer's entitlement history.
- Adds `ApiStoreProduct`, a product backed by Superwall API data, used for custom store products. 

## Breaking Changes
- System back presses are now forwarded into the paywall as a `back_button_input` message instead of dismissing it directly: multi-page flows navigate back one page, and paywalls with nowhere to go back (root page, single page) close themselves through the standard manual-close path (`Declined`/`ManualClose`) — so single-page paywalls dismiss the same as before, from the app's perspective. When `reroute_back_button` is enabled in Paywall settings, the `PaywallOptions.onBackPressed` app callback keeps first refusal before the press is forwarded. Paywalls built on runtimes that predate `back_button_input` will ignore the press; this means that previously existing Multi-page paywalls, if republished, will now navigate back inside the paywall once republished.
- Removes the deprecated `SuperwallBillingFlowParams.Builder.setSkuDetails(SkuDetails)`. Billing Library 9 removes `SkuDetails` entirely, so this method can no longer exist. Use `setProductDetailsParamsList(...)` with `ProductDetails` instead.
- Removes the unused internal `com.superwall.sdk.billing.SWProduct`, which wrapped the now-removed `SkuDetails`.
- Internal purchase-history queries now resolve current purchases via `QueryPurchasesParams` — Billing Library 9 removes the purchase-history APIs (`queryPurchaseHistoryAsync`, `QueryPurchaseHistoryParams`).
- **Impact:** if your app still calls the removed Billing Library APIs (`SkuDetails`, `SkuDetailsParams`, `querySkuDetailsAsync`, `queryPurchaseHistoryAsync`, `BillingClient.SkuType`, or the no-arg `enablePendingPurchases()`), it will no longer compile once it picks up Billing 9 through this SDK. Migrate those call sites to the `ProductDetails` APIs before upgrading; the [migration guide](https://developer.android.com/google/play/billing/migrate-gpblv9) has a mapping of every removed API to its replacement.
- **Please test your billing and purchasing flows before shipping this upgrade.** Because the Billing Library is resolved to a single version across your app, upgrading Superwall also upgrades Billing for everything else that depends on it. If you use Google Play Billing directly, or another subscription provider such as RevenueCat, Adapty or Purchasely, make sure that provider's SDK supports Billing 9 and run through purchase, restore and subscription-status flows end to end.
- **If you use other subscription management libraries (RC, Purchasely, Adapty) and they do not support Play Billing 9:** you can pin the Billing Client version to 8 in the following way.

  Add this to your app module's `build.gradle.kts`, outside the `android { }` block:

  ```kotlin
  configurations.all {
      resolutionStrategy.force("com.android.billingclient:billing:8.3.0")
  }
  ```

  Or in Groovy (`build.gradle`):

  ```groovy
  configurations.all {
      resolutionStrategy.force 'com.android.billingclient:billing:8.3.0'
  }
  ```

  You can confirm which version you end up with via `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` — look for `com.android.billingclient:billing:9.1.0 -> 8.3.0`. Billing 8 still satisfies Google's August 31, 2026 requirement, so this is a safe interim state, and no Superwall functionality is lost: the SDK works on both 8.x and 9.x.

  Note that a `-dontwarn com.android.billingclient.api.QueryPurchaseHistoryParams` ProGuard rule is **not** a fix. It silences the R8 error and lets the build through, but then throws at runtime.

## ⚠️ Minimum SDK version raised to 23

Google Play Billing Library 9 requires Android 6.0 (API 23), so the SDK's `minSdk` is now **23** (previously 21). If your app's `minSdk` is below 23, you'll need to raise it to pick up this release — devices on Android 5.x will no longer receive app updates that include this SDK version.

## Deprecations

- Deprecates `PurchaseController.purchase(activity, productDetails, basePlanId, offerId)` in favor of the `StoreProduct`-based method above. Existing implementations keep working unchanged — the new method's default implementation routes Google Play purchases to the deprecated one — but purchasing custom store products requires implementing the new method.

## 2.7.23

## Fixes
- Fix paywall inputs silently dropping all non-Latin keyboard text (Cyrillic, Korean, Thai, emoji, etc.). The webview no longer replaces Chromium's `InputConnection` with a dummy one unless `isGameControllerEnabled` is set, restoring the full IME pipeline (composition, autocorrect, swipe typing, autofill) for everyone else.
- Ensure that errors thrown when user lacks billing do not propagate to the app

## 2.7.22

## Enhancements
- Always notify backend of purchased entitlements 
- Adds a 5 second timeout to resolving latest purchases, allowing non-play store purchases to resolve

## Fixes
- Fix a dead buy button when re-presenting a cached paywall in the same session after a purchase, for both `register()` and embedded paywalls (`getPaywall`/`getPaywallView`). Per-presentation transient state (loading spinner and presentation-prepared flag) is now reset on each new presentation, so it no longer leaks from a previous presentation that was stopped without a finishing teardown.

## 2.7.21

## Enhancements

- Adds `fontScale` and `fontSize` device attributes for the system text size.
- Memoizes the device template used for audience-filter evaluation and paywall templating. The template is now rebuilt only when one of its mutable inputs (identity, entitlements, subscription status, interface style, platform wrapper, etc.) changes, while time-derived fields are recomputed on every read. This removes a full JSON round trip and repeated system lookups from every `register()` call.

## Fixes
- Fix a bug causing paywall destroying on backgrounding
- Ensures that paywall instances no longer overwrite each other's instance experiment ID

## 2.7.20

## Enhancements

- Adds `storeFrontCountryCode` property
- Adds `PaywallOptions.loadingColor` to options enabling you to theme the circular progress bar 
- Adds `fontScale` and `fontSize` device attributes for the system text size.
L
## Fixes
- Fix a bug causing web redemption entitlements to be ignored in restoration tracking logic for users of purchase controller
- Fix paywall presentation being fully torn down when the app was backgrounded without the paywall being dismissed, while keeping `paywall_close`/`paywall_open` dispatched when the paywall leaves and returns to the screen

## 2.7.19

## Enhancements

- Added `EventTrackingBehavior` enum and `SuperwallOptions.eventTrackingBehavior` property for GDPR-compliant event collection control. Use `ALL` (default) to track everything, `SUPERWALL_ONLY` to suppress user-initiated tracking, trigger fires, and user-attribute updates while keeping internal SDK events, or `NONE` to stop all event collection entirely. The behavior can also be changed at runtime via `Superwall.instance.eventTrackingBehavior`.
- Deprecated `SuperwallOptions.isExternalDataCollectionEnabled`. Setting it to `false` now maps to `SUPERWALL_ONLY`; setting it back to `true` maps to `ALL`.

## 2.7.18

## Enhancements

- Adds `singularDeviceId` as an `AttributionProvider`.

## 2.7.17

## Fixes

- Fix paywall not dismissing after web redemption

## 2.7.16

## Enhancements
- Improves resilience in cases where configuration is not yet retrieved
- Exposes Transaction abandon events to paywalls

## Fixes
- Fixes issue with popups displaying wrong on older API versions

## 2.7.15

## Enhancements
- Improves preloading logic to reduce number of preloaded paywalls for certain campaign types
- Improve display of periodic price in some cases

## Fixes
- Fix dropping delegate events when an error occurs
- Fix overenthusiastic delivery of `subscriptionStatus_didChange` events on minor changes

## 2.7.14

## Fixes

- Fixes test mode products not being loaded properly in PW
- Improve exponential backoff retry for Play Service unavailable
- Fix Custom Info date serialization issues

## 2.7.13

## Fixes
- Fix `device.appVersionPadded` and `device.sdkVersionPadded` emitting non-ASCII digits on devices whose default locale uses a non-Latin numbering system (e.g. `ar-EG`, `fa-IR`, `bn-BD`), which caused audience-rule version comparisons to misbucket affected users.
- Ensures timeout applies to HttpUrlConnection for enrichment and subscription API's
- Remove unnecessary sync access causing ANR lock in React Native

## 2.7.12

## Enhancements
- Add customer info to paywall info and tracked events
- Add stripe/paddle intro offer eligibility

## Fixes
- Fix dismiss animation for bottom sheets and modals on newer Samsung devices

## 2.7.11

## Enhancements
- Improved startup performance and reduced blockage of caller threads
- Add `PaywallOptions.preloadDeviceOverrides` - this allows you to override `shouldPreload` for different device tiers, i.e. disable it for low-end devices. For more details, see KDoc.

## Fixes
- Reduce CookieManager ANR potential
- Fix concurrency issues with double onFinished calls being invoked

## 2.7.10

## Potentially impactful changes
- Billing errors on register are now wrapped in `SubscriptionStatusTimeout` errors
- This is used to clarify that the status is timing out due to billing errors. If you are depending on the `NoPaywallView` to distinguish between these, ensure you are checking for the proper status.

## Enhancements
- Adds onboarding analytics
- Adds prioritized preloading support
- Improved error handling

## Fixes
- Prevents paywalls from dismissing on return from deep link
- Fixes deadlock in `SerialTaskManager`
- Fix issues with bottom sheet on certain Samsung devices

## 2.7.9

## Fixes
- Fix review dialog closing paywall

## 2.7.8

## Fixes
- Fix serialization issue with R8 and dates
- Fix scope cancellation for test mode

## 2.7.7

## Enhancements
- Adds support for local resource loading in paywalls via `Superwall.instance.localResources`

## Fixes
- Fix issues with stripe period types failing to deserialize

## 2.7.6

## Fixes
- Fix concurrency issue with early paywall displays and product loading
- Improve edge case handling in billing
- Improve paywall timeout cases and failAt stamping
- Fix issue with param templating in re-presentation
- Fix race issue with test mode

## 2.7.5

## Enhancements
- Add appstack integration attribute identifier

## Fixes
- Ensure test mode does not interfere with expo
- Ensure isActive is properly returned and not calculated via expiration date
- Fix potential memory leak when webview crashes
- Ensure O(n) cleanup doesn't run multiple times

## 2.7.4

## Enhancements

- Adds support for "Test Mode", which allows you to simulate in-app purchases without involving Google Play. Test Mode can be enabled through the Superwall dashboard by marking specific users as test store users, or activates automatically when a an application ID mismatch is detected or behavior is set to `ALWAYS`. When active, a configuration modal lets you select starting entitlements and override free trial availability. Purchases are simulated with a UI that lets users complete, abandon, or fail transactions, with all purchase events firing normally for end-to-end paywall testing.
- Improved logging in web entitlement and entitlement redeeming for easier debugging
- Adds active entitlements to subscription status change event
- Ensures purchases are always queried with connected clients and retried in background
- Adds `expirationDate`, `subscriptionGroupId` and `offerId` to `StoreTransactionType`

## Fixes
- Improve rounding to match editor's pricing consistently

## 2.7.3

### Enhancements
- Adds state and params to `PaywallInfo` for `PaywallClose` events

## 2.7.2.

### Fixes
- Fixes issue with `enableExperimentalDeviceVariables` option causing subscription status sync to fail

## 2.7.1

### Enhancements
- Adds improved constructors for `SuperwallOptions`,`PaywallOptions` and `PaywallPresentationHandler`, allowing a DSL like usage,i.e. ` PaywallPresentationHandler { onPresent { ... } }` 
- Adds haptic feedback action support

### Fixes
- Ensures poster is always visible on video preview
- Fix bug with loading not dismissing post purchase if user remains in paywall
- Fix warning about old edge-to-edge API usages
- Fix shimmerview theme warnings and memory leak

## 2.7.0

### Enhancements
- Enables paywall post-purchase action execution instead of dismissing
- Enables triggering custom callback requests from paywall
- Adds a new method to PaywallPresentationHandler called onCustomCallback that allows user to handle custom callback requests
- Adds retrieving of paywall state inside paywall info
- Adds support for new one time purchases with purchase options and offers 
- Update Superscript to version 1.0.13, find more in the [Superscript changelog](https://github.com/superwall/superscript/releases/tag/1.0.13)

## Deprecations
- Deprecated `paywallWebviewLoad_timeout` - this event was causing confusion due to it's naming, leading to it being deprecated

## Fixes
- Fixes late initialization authorization issue for Stripe checkouts
- Improves how Shimmer duration is measured
- Fixes wrong redemption type being displayed due to integration attributes

## 2.6.8

### Enhancements
- Adds microphone permission

### Fixes
- Fixes error when redeeming external purchases

## 2.6.7

### Enhancements
- Adds permission granting and callbacks to/from paywalls
- Adds `PaywallPreloadStart` and `PaywallPreloadComplete` events

### Fixes
- Fix handling of deep links when paywall is detached
- Enables permission granting from paywall and callbacks
- Fix crash when handling drawer style paywalls with 100% height
 
## 2.6.6

## Enhancements
- Add dynamic notification support and scheduling enabling deeper personalization of notifications 
- Provides a `CustomerInfo` class API, allowing you to observe the customer's purchases and subscription lifecycle via `Superwall.instance.customerInfo` flow
- Provides a new delegate method to observe customer info changes - `fun customerInfoDidChange(from: CustomerInfo, to: CustomerInfo)`  
- Provides a `CustomerInfoDidChange` event to track customer info changes
- Overrides `Collection<Entitlement>.plus`and `.toSet` methods to ensure our merging methods are used.
- Provides a `userAttributesDidChange(newAttributes: Map<String, Any>)` method in Superwall Delegate to track external (i.e. paywall) attribute changesg
- Allows triggering a `transaction_abandon` offer on a `paywall_decline` offer and vice-versa, whereas previously it would trigger a presentation error. 
- Add a `Superwall.teardown` method and `Superwall.instance.refreshConfiguration()` for development with hot-reload based frameworks

##  ⚠️ Warning ⚠️
If you are using a Purchase Controller and web2app or app2web purchases, you will have to update your purchase controller
to listen to `Superwall.instance.customerInfo` which will provide you with the relevant web entitlements and call
`setSubscriptionStatus` accordingly.

## 2.6.5

## Dependencies
- Reverts `androidx.lifecycle:lifecycle-runtime-ktx` to 2.8.4 to ensure old Compose BOM compatiblity

## Enhancements
- Improves error messaging in play store errors

## Fixes
- Fixes edge case bug with wrong entitlement being matched in cases where product ID's match and base plans differentiate by suffix only
- Fixes issue with composable paywall state updates not firing in onAttach

## 2.6.4

## Enhancements
- Improves error and timeout handling
- Hardens paywall recreation in case of render process crash

## 2.6.3

## Enhancements
- Adds `productIdentifier` to RedemptionResult's `PaywallInfo` object

## Fixes
- Fixes nested scrolling issue in Modal webviews
- Removes node removal for `com.google.android.gms.permission.AD_ID` from Manifest
- Ensures remote entitlements in the background refresh without feature flags

## 2.6.2

## Enhancements
- Adds `Superwall.instance.consume(purchaseToken)` method to help easily consume in-app purchases

## Fixes
- Fixes issue with deeplink params not being handled properly in some cases
- Fixes issue with Drawer and Modal displays on Android 14 Samsung devices
- Fixes selection issue with some OTP, ensures after consuming the Status is synced

## 2.6.1

## Enhancements
- Enables Stripe and Paddle checkout via in-app payment sheets
- Improves product handling and redemption for Stripe and Paddle

## Fixes
- Fixes issue with Google's Play Billing library auto-reconnection

## 2.6.0 ⚠️ [Deprecated]

## Notes
- This version is deprecated due to discovery of an issue in Play Billing library which could cause runtime issues
- Please use version 2.6.1

## 2.5.8

## Fixes
- Fix lifetime purchase entitlements not being discovered in some cases on purchase
- Fix potential ANR issues where some animations would end up looping over on main thread
- Fix webview client not behaving properly when using a resetted paywall

## 2.6.0-alpha

- Add app2web support, allowing users to purchase Stripe or Paddle products without leaving your app
- Add `PaymentSheet` purchase type enabling quick bottom sheet purchases
- Add support for Android app links purchase redeeming

## 2.5.7

## Fixes
- Fix `demandScore` and `demandTier` getting removed from some events
- Fixes paywall navigation resetting after backgrounding
- Removes webview flags which can cause off-screen render issues

## 2.5.6

## Enhancements

- Add support for rerouting back button if enabled in paywall settings
  - Handled by `SuperwallOptions.PaywallOptions.onBackPressed`, which enables you to consume the back press or let the SDK consume it
- Add support for redeeming web entitlements with Paddle

## Fixes
- Fix binary .so file regression to ensure 16kb page size compatibility
- Fix potential issue with paywall not dismissing due to paywall_decline concurrency issue

## 2.5.5

## Enhancements
- Expose `signature` on `StoreTransaction`

## Fixes
- ⚠️ Important - in the recent versions we have added usage of Google AppSetId and AdID to enable automatic attribution with Google's ad networks.
- Due to issues with Google's detection of the usage, they have been removed temporarily and will be added back once the issue is resolved.
- As an alternative, you can set those attribution identifiers using `AttributionProvider.GOOGLE_APP_SET | AttributionProvider.GOOGLE_ADS`

## 2.5.4

## Enhancements
- `PaywallComposable` now reapplies theme on system change and `PaywallView` now exposes an `onThemeChanged()` method
- `DeepLink` event now exposes query params

## 2.5.3

## Enhancements
- Adds ability to specify a custom height and corner radius for the drawer presentation style.
- Adds ability to display a `Popup` presentation style
- Adds ability to request reviews from paywall actions, including:
  - Value `device.reviewRequestCount` that returns total request counts
  - Method `device.reviewRequestsInHour|Day|Week|Year|reviewRequestsSinceInstall` computed methods for granular targeting
- Adds `Superwall.instance.setIntegrationAttributes` method enabling you to set integration identifiers for the users from different platforms (Adjust, Mixpanel, Meta, etc.)
- Adds `Superwall.instance.showAlert` method enabling you to easily show an alert over the current paywall
- Adds `PaywallOptions.timeoutAfter` to easily control timeout of paywalls when not using fallback loading
- Adds `Superwall.instance.setIntegrationAttributes` and `Superwall.instance.integrationAttributes` to set integration identifiers (i.e. Mixpanel, Appsflyer, etc)
- Adds user attributes to `TransactionComplete` and `PaywallOpen` events
- Adds device ID to device attributes

## Fixes

- Fixes memory leak issues in `PaywallBuilder` would keep the paywall view alive in some cases
- Fixes issue where some events would be missing properties

## 2.5.1

## Enhancements
- Improves subscribed user experience in cases with slow configuration 

## 2.5.0

## Enhancements
- Updates Google Play billing library to v8. Unfortunately, Google has broken backwards compatibility with previous versions, so if you're using the standalone library too ensure it is compatible with v8.
- Adds kotlin version to device variables

## Fixes
- Reduces noisy logging when product is missing an offer
- Ensures that getting experimental properties works for consumable products


## 2.4.1

## Fixes
- Google Play Billing integration with newer libraries (such as RC 9.*)
- Reduces noisy logging when product is missing an offer
- Ensures that getting experimental properties works for consumable products

## 2.4.0

## Enhancements
- Increases superscript version to 1.0.2 with improved type and null safety

## 2.3.3

## Fixes
- Ensure properties are always properly serialized

## 2.3.2

## Enhancements
- Adds new properties to count placement occurrences in specific time: `placementsInHours`, `placementsInDay`, `placementsInWeek`, `placementsInMonth`, `placementsSinceInstall`

## Fixes
- Fixes an issue where a redemption could succeed but throw an error
- Fixes an issue with receipt manager when there is no purchases and experimental properties are enabled

## 2.3.1

## Fixes
- Fixes an issue where entitlements would not be reset on time
- Ensures `redeem` is only done on initial config not on config refresh

## Enhancements

- Adds `overrideProductsByName` property to allow globally overriding products on paywalls. This property accepts a map of product names to product identifiers (strings). Local overrides provided via `PaywallOverrides` take precedence over global overrides.
- Adds `ProductOverride` sealed class to provide flexible product override handling with support for both product IDs and `StoreProduct` objects.

## 2.3.0

## Enhancements

- Deprecated `Superwall.instance.handleDeepLink` in favor of static `Superwall.handleDeepLink` to ensure links received before `configure` completion are handled properly
- Adds `externalAcountId`, provided to Google Play billing upon purchase as a SHA256 of the userId or the userId itself if `passIdentifiersToPlayStore` option is provided.
- Adds a `SuperwallOption` named `enableExperimentalDeviceVariables`. When set to true, this enables additional device-level variables: `latestSubscriptionPeriodType`, `latestSubscriptionState`, and `latestSubscriptionWillAutoRenew`. These properties provide information about the most recent Google Play subscription on the device and can be used in audience filters. Note that due to their experimental nature, they are subject to change in future updates.
- Update `com.android.billingclient` to version 7.1.1 to align with Google's latest requirements

## Fixes
- Fixes issues with paywall destruction when activity performs a hot reload (i.e. during update)
- Fixes issue where the feature block would be triggered on non-gated paywalls when the app is minimised

## 2.2.3

## Fixes
- Fix potential issue with device enrichment and attributes synchronisation causing a lock

## 2.2.2

## Enhancements

- Adds `demandScore` and `demandTier` to device attributes using an off-device advanced machine learning model. A user is assigned these based on a variety of factors to determine whether they're more or less likely to convert and can be used within audience filters.
- Adds `deviceTier` to the device attributes using an on-device scoring system to place the device in a tier based on it's capabilities. This can be used in audience filters to display different paywalls based on the user's device capabilities. The value can be one of the following values `ultraLow`, `low`, `mid`, `high`, `ultra_high`, `unknown`. NOTE: This property is still experimental

## Fix

- Fixes potential issue in `web2app` with subscription being overriden by the polling due to extra API calls 

## 2.2.0

## Enhancements
- Updates binaries to work on 16kb page sizes

## 2.1.2

## Fixes
- Fix issue with deep link referrer throwing a DeadObjectException

## 2.1.1

## Enhancements

- Add optimisticLoading paywall option that hides the shimmer when HTML is loaded
- Prevent stopping the paywall handler listening with onDismiss when reason is None
- Improve PaywallBuilder API for non-kotlin and non-coroutine users
- Expose `deviceAttributes()` function to retrieve session device attributes 


## 2.1.0

## Enhancements

- Updates kotlin version to 2.0.21
- Updates `compileSDK` to 35
- Adds web checkout and redemption support
- Adds SuperwallDelegate methods `willRedeemLink` and `didRedeemLink`

## Fixes
- Removes lock while reading cache that could cause ANR on the main thread
- Fixes issue where experiment and variant ID would be missing due to concurrency issues

## 2.1.0-beta.1

## Enhancements

- Updates kotlin version to 2.0.21
- Updates `compileSDK` to 35
- Adds web checkout and redemption support
- Adds SuperwallDelegate methods `willRedeemLink` and `didRedeemLink`

## 2.0.8

## Fixes
- Fixes the serialization issue with Kotlin 2.0 

## 2.0.7

## Enhancements
- Improves how errors are handled when loading, improving the UX and reloading in real failure cases
- Added `device.subscriptionStatus` to the device object 

## Fixes
- Fixes an issue where users of kotlin 2.0 would experience a `NoAudienceMatch` when evaluating rules

## 2.0.6

## Fixes
- Fix potential crash while setting render priority

## 2.0.5

## Fixes
- Fix issue with `original_transaction_id` missing when using a `PurchaseController`

# 2.0.4

## Enhancements
- Provide overloads for Java interop
- Provide utility functions for Java interop with `PurchaseController`

# 2.0.3

## Enhancements

- Renames `SuperwallPlacement` back to `SuperwallEvent`

# 2.0.2

## Fixes

- Fixes issue with `NoAudienceMatch` appearing on some devices and issues with certain campaign rules

# 2.0.1

## Enhancements
- Changes back to `handleSuperwallEvent` naming with a deprecation notice and a typealias for previous methods

## Fixes
- Removes extra failure logging when displaying alerts
- Finds nearest activity instead of relying just on Context in `PaywallComposable`
- Improves cleanup in `PaywallComposable`

# 2.0.0

Our 2.0.0 release brings some major and minor changes to both our API's and core features. For more information, please look at our [migration docs](https://superwall.com/docs/migrating-to-v2-android)

## Enhancements

- Adds `PaywallBuilder` class as an alternative to existing `getPaywallView` method. This provides a cleaner API and an ability to change purchase loading bar and shimmer view.
- Ensure safety of static webview calls that are known to fail randomly due to Webview's internal issues
- Adds `purchase` method to `Superwall` you can use to purchase products without having to resort on paywalls. To purchase a product you can pass it in one of the following objects:
  - Google Play's `ProductDetails`
  - Superwall's `StoreProduct` object
  - Or a string containing the product identifier, i.e. `Superwall.instance.purchase("product_id:base_plan:offer")`
- Adds `restorePurchases` method to `Superwall` you can use to handle restoring purchases
- Adds `getProducts` method to `Superwall` you can use to retrieve a list of `ProductDetails` given the product ID, i.e.  i.e. `Superwall.instance.purchase("product_id:base_plan:offer")`
- Adds support for observing purchases done outside of Superwall paywalls. You can now observe purchases done outside of Superwall paywalls by setting the `shouldObservePurchases` option to true and either:
  - Manually by calling `Superwall.instance.observe(PurchasingObserverState)` or utility methods `Superwall.instance.observePurchaseStart/observePurchaseError/observePurchaseResult`
  - Automatically by replacing `launchBillingFlow` with `launchBillingFlowWithSuperwall`. This will automatically observe purchases done outside of Superwall paywalls.
- Adds consumer proguard rules to enable consumer minification
- `Superwall.instance` now provides blocking or callback based version of multiple calls, suffixed with `*Sync`
- Improves preloading performance and reduces impact on the main thread
- Reduces minSDK to 22


## Breaking Changes

- `SuperwallPaywallActivity` and `PaywallView` have been moved into `com.superwall.sdk.paywall.view` package from `com.superwall.sdk.paywall.vc` package.
- Removes `PaywallComposable` and Jetpack Compose support from the main SDK artifact in favor of `Superwall-Compose` module for Jetpack Compose support:
  - You can find it at `com.superwall.sdk:superwall-compose:2.0.0-alpha`
  - Usage remains the same as before, but now you need to include the `superwall-compose` module in your project.
- Removed methods previously marked as Deprecated
- `SubscriptionStatus.Active` now takes in a set of `Entitlements`, while `Inactive` and `Active` have been turned into objects.
- `Superwall.instance.register` now uses `placement` instead of `event` as the argument name
- `preloadPaywalls` now uses `placementNames` instead of `eventNames` as the argument name
- `PaywallPresentationHandler.onDismiss` now has two arguments, `PaywallInfo` and `PaywallResult`
- `PaywallComposable` now uses `placement` argument instead of `event`
- `TriggerResult.NoRuleMatch` and `TriggerResult.EventNotFound` have been renamed to `TriggerResult.NoAudienceMatch` and `TriggerResult.PlacementNotFound`
- `PresentationResult.NoRuleMatch` and `PresentationResult.EventNotFound` have been renamed to `PresentationResult.NoAudienceMatch` and `PresentationResult.PlacementNotFound`
- `SuperwallEvent` has been renamed to `SuperwallPlacement`, belonging properties with `eventName` have been renamed to `placementName`
- `SuperwallEventInfo` has been renamed to `SuperwallPlacementInfo`
- `ComputedPropertyRequest.eventName` has been renamed to `ComputedPropertyRequest.placementName`
- `Superwall.instance.events` has been renamed to `Superwall.instance.placements`
- `LogScope.events` has been renamed to `LogScope.placements`
- `PaywallPresentationRequestStatusReason.EventNotFound` has been renamed to `PaywallPresentationRequestStatusReason.PlacementNotFound`
- `PaywallSkippedReason.EventNotFound` has been renamed to `PaywallSkippedReason.PlacementNotFound`
- `SuperwallDelegate.handleSuperwallEvent` method has been renamed to `SuperwallDelegate.handleSuperwallPlacement`
- Removed `PurchaseResult.Restored`

# 2.0.0-beta.5

## Breaking changes
- `Superwall.instance.register` now uses `placement` instead of `event` as the argument name
- `preloadPaywalls` now uses `placementNames` instead of `eventNames` as the argument name
- Superwall's `PaywallPresentationHandler.onDismiss` now has two arguments, `PaywallInfo` and `PaywallResult`
- `PaywallComposable` now uses `placement` argument instead of `event`
- Remove `PurchaseResult.Restored`

# 2.0.0-beta.4

## Breaking changes
- `SuperwallEvents.entitlementStatusDidChange` has been renamed to `SuperwallEvents.subscriptionStatusDidChange`
- `SuperwallDelegate.entitlementStatusDidChange` has been renamed to `SuperwallEvents.entitlementStatusDidChange`
- `TriggerResult.NoRuleMatch` and `TriggerResult.EventNotFound` have been renamed to `TriggerResult.NoAudienceMatch` and `TriggerResult.PlacementNotFound`
- `PresentationResult.NoRuleMatch` and `PresentationResult.EventNotFound` have been renamed to `PresentationResult.NoAudienceMatch` and `PresentationResult.PlacementNotFound`

## 2.0.0-beta.3

### Breaking changes

- `SuperwallEvent` has been renamed to `SuperwallPlacement`, belonging properties with `eventName` have been renamed to `placementName`
- `SuperwallEventInfo` has been renamed to `SuperwallPlacementInfo`
- `ComputedPropertyRequest.eventName` has been renamed to `ComputedPropertyRequest.placementName`
- `Superwall.instance.events` has been renamed to `Superwall.instance.placements`
- `LogScope.events` has been renamed to `LogScope.placements`
- `PaywallPresentationRequestStatusReason.EventNotFound` has been renamed to `PaywallPresentationRequestStatusReason.PlacementNotFound`
- `PaywallSkippedReason.EventNotFound` has been renamed to `PaywallSkippedReason.PlacementNotFound`
- `SuperwallDelegate.handleSuperwallEvent` method has been renamed to `SuperwallDelegate.handleSuperwallPlacement`

## 2.0.0-beta.2

### Breaking Changes

- API Changes:
  - Migration of `setEntitlementStatus` to `setSubscriptionStatus`
  - Exposing `Superwall.instance.entitlementsStatus`
  - Migration of `SuperwallDelegate.entitlementStatusDidChange` to `SuperwallDelegate.subscriptionStatusDidChange`

## 2.0.0-beta.1

## Enhancements

- Add `PaywallBuilder` class as an alternative to existing `getPaywallView` method. This provides a cleaner API and an ability to change purchase loading bar and shimmer view.
- Add callback versions of new 2.0 methods
- Ensure safety of static webview calls that are known to fail randomly due to Webview's internal issues


## 2.0.0-Alpha.1

### Breaking Changes

- `SuperwallPaywallActivity` and `PaywallView` have been moved into `com.superwall.sdk.paywall.view` package from `com.superwall.sdk.paywall.vc` package.
- Removes `PaywallComposable` and Jetpack Compose support from the main SDK artifact in favor of `Superwall-Compose` module for Jetpack Compose support:
  - You can find it at `com.superwall.sdk:superwall-compose:2.0.0-alpha`
  - Usage remains the same as before, but now you need to include the `superwall-compose` module in your project.
- Removed methods previously marked as Deprecated
- Removes `SubscriptionStatus`, together with belonging update methods and `subscriptionStatusDidChange` callback.
- These are replaced with `EntitlementStatus` and `entitlementStatusDidChange` callback. You can find more details on this migration in our docs.

### Enhancements
- Adds `purchase` method to `Superwall` you can use to purchase products without having to resort on paywalls. To purchase a product you can pass it in one of the following objects:
  - Google Play's `ProductDetails`
  - Superwall's `StoreProduct` object
  - Or a string containing the product identifier, i.e. `Superwall.instance.purchase("product_id:base_plan:offer")`

- Adds `restorePurchases` method to `Superwall` you can use to handle restoring purchases
- Adds `getProducts` method to `Superwall` you can use to retrieve a list of `ProductDetails` given the product ID, i.e.  i.e. `Superwall.instance.purchase("product_id:base_plan:offer")`

- Adds support for observing purchases done outside of Superwall paywalls. You can now observe purchases done outside of Superwall paywalls by setting the `shouldObservePurchases` option to true and either:
  - Manually by calling `Superwall.instance.observe(PurchasingObserverState)` or utility methods `Superwall.instance.observePurchaseStart/observePurchaseError/observePurchaseResult`
  - Automatically by replacing `launchBillingFlow` with `launchBillingFlowWithSuperwall`. This will automatically observe purchases done outside of Superwall paywalls.
- Adds consumer proguard rules to enable consumer minification
- Reduces minSDK to 22
- Adds `purchaseToken` to purchase events
- `Superwall.instance` now provides blocking or callback based version of multiple calls, suffixed with `*Sync`
- Improves preloading performance and reduces impact on the main thread

## 1.5.5

## Fixes
- Fixes potential distribution issues for variant selection in edge cases
- Fixes potential memory leaks of paywall calling activity


## 1.5.4

## Fixes
- Fixes issue when a paywall would dismiss with `ForNextPaywall` but next paywall could not be shown due to triggers or limits. Now it resolves into the proper dismiss status.

## 1.5.3

### Enhancements
- Add `purchaseToken` to TransactionComplete

## 1.5.2

### Fixes
- Fix chromium crashes caused by race conditions in webview's implementation

## 1.5.1

### Enhancements
- Updates superscript dependencies to reduce minSDK version

### Fixes
- Adds consumer proguard rules to avoid minifying JNA classes during minification

## 1.5.0

### Enhancements

- Adds `shimmerView_start` and `shimmerView_complete` events to track the loading of the shimmer animation.
- Makes `hasFreeTrial` match iOS SDK behavior by returning `true` for both free trials and non-free introductory offers
- Adds `Superwall.instance.events` - A SharedFlow instance emitting all Superwall events as `SuperwallEventInfo`. This can be used as an alternative to a delegate for listening to events.
- Adds a new shimmer animation
- Adds support for SuperScript expression evaluator

### Fixes

- Fixes concurrency issues with subscriptions triggered in Cordova apps 

## 1.5.0-beta.2

## Enhancements
- Adds `shimmerView_start` and `shimmerView_complete` events to track the loading of the shimmer animation.
- Makes `hasFreeTrial` match iOS SDK behavior by returning `true` for both free trials and non-free introductory offers

## 1.5.0-beta.1

## Enhancements
- Adds `Superwall.instance.events` - A SharedFlow instance emitting all Superwall events as `SuperwallEventInfo`. This can be used as an alternative to a delegate for listening to events.
- Adds a new shimmer animation
- Adds support for SuperScript expression evaluator

## 1.4.1

### Enhancements
- Adds `appVersionPadded` attribute

### Fixes
- Fixes issue where `PaywallPresentationHandler.onError` would be skipped in case of `BillingError`s

## 1.4.0

## Enhancements

- Improves paywall loading and preloading performance
- Reduces impact of preloading on render performance
- Updates methods to return `kotlin.Result` instead of relying on throwing exceptions
- This introduces some minor breaking changes:
  - `configure` completion block now provides a `Result<Unit>` that can be used to check for success or failure
  - `handleDeepLink` now returns a `Result<Boolean>`
  - `getAssignments` now returns a `Result<List<ConfirmedAssignments>>`
  - `confirmAllAssignments` now returns a `Result<List<ConfirmedAssignments>>`
  - `getPresentationResult` now returns a `Result<PresentationResult>`
  - `getPaywallComponents` now returns a `Result<PaywallComponents>`
- Removes Gson dependency
- Adds `isScrollEnabled` flag to enable remote control of Paywall scrollability
- Adds `PaywallResourceLoadFail` event to enable tracking of failed resources in Paywall
- Improves bottom navigation bar color handling

## Fixes
- Fixes issue where paywalls without fallback would fail to load and missing resource would cause a failure event
- Fixes issue with `trialPeriodDays` rounding to the higher value instead of lower, i.e. where `P4W2D` would return 28 days instead of 30, it now returns 30.
- Fixes issue with system navigation bar not respecting paywall color
- Fixes issues with cursor allocation in Room transaction
- Improves handling of chromium render process crash

## 1.4.0-beta.3

- Fixes issue where paywalls without fallback would fail to load and missing resource would cause a failure event

## 1.4.0-beta.2

## Enhancements

- Removes Gson dependency
- Adds `isScrollEnabled` flag to enable remote controll of Paywall scrollability

## Fixes
- Fixes issue with `trialPeriodDays` rounding to the higher value instead of lower, i.e. where `P4W2D` would return 28 days instead of 30, it now returns 30.
- Fixes issue with system navigation bar not respecting paywall color
- Reduces impact of preloading on render performance
- Fixes issues with cursor allocation in Room transaction


## 1.4.0-beta.1

- Updates methods to return `kotlin.Result` instead of relying on throwing exceptions
- This introduces some minor breaking changes:
  - `configure` completion block now provides a `Result<Unit>` that can be used to check for success or failure
  - `handleDeepLink` now returns a `Result<Boolean>`
  - `getAssignments` now returns a `Result<List<ConfirmedAssignments>>`
  - `confirmAllAssignments` now returns a `Result<List<ConfirmedAssignments>>`
  - `getPresentationResult` now returns a `Result<PresentationResult>`
  - `getPaywallComponents` now returns a `Result<PaywallComponents>`
  
## 1.3.1

### Fixes
- Fixes issue when destroying activities during sleep would cause a background crash
- Fixes issue when using Superwall with some SDK's would cause a crash (i.e. Smartlook SDK)

## 1.3.0

### Enhancements
- The existing `getPaywall` method has been deprecated and renamed to `getPaywallOrThrow`. The new `getPaywall` method now returns a `kotlin.Result<PaywallView>` instead of throwing an exception.
- Adds a new option to `SuperwallOptions` - `passIdentifiersToPlayStore` which allows you to pass the user's identifiers (from `Superwall.instance.identify(userId: String, ...)`) to the Play Store when making a purchase. Note: When passing in identifiers to use with the play store, please make sure to follow their [guidelines](https://developer.android.com/reference/com/android/billingclient/api/BillingFlowParams.Builder#setObfuscatedAccountId(java.lang.String).
- Adds `Superwall.instance.confirmAllAssignments()`, which confirms assignments for all placements and returns an array of all confirmed experiment assignments. Note that the assignments may be different when a placement is registered due to changes in user, placement, or device parameters used in audience filters.

### Fixes

- Fixes issues with Paywall sometimes not displaying when returning from background 
- Fixes issue with SDK crashing when WebView is not available
- Fixes issue with `SuperwallPaywallActivity` NPE
- Update visibility of internal `getPaywall` methods to `internal` to prevent misuse

## 1.2.9

### Fixes

- Fixes issues with `MODAL` presentation style and scrolling containers
- Fixes issues with `FULLSCREEN` presentation style rendering behind navigation

## 1.2.8

### Fixes
- Fixes issues with Paywall presentation styles not being properly passed

## 1.2.7

### Enhancements
- Exposes current configuration status via `Superwall.instance.configurationStatus`

### Fixes
- Fixes issues with Paywall previews not loading

## 1.2.6

### Fixes
- Fixes issue where the paywall would not show in some cases when using `minutes_since`
- Fixes issue with wrong URL being logged when a paywall fails to load

## 1.2.5

### Enhancements
- Adds a `Modifier` to `PaywallComposable` to allow for more control
- Adds a `PaywallView.setup(...)` method to allow for easy setup when using `PaywallView` directly
- Adds support for `MODAL` presentation style

### Fixes
- Fixes issue with displaying `PaywallComposable`
- Resolves issue where users would get `UninitializedPropertyAccessException` when calling `Superwall.instance`

## 1.2.4

### Enhancements
- For users who are not able to upgrade their AGP or Gradle versions, we have added a new artifact `superwall-android-agp-7` which keeps compatibility.

### Enhancements

- Fixes issue with decoding custom placements from paywalls.

## 1.2.3

### Enhancements

- Expose `placementName`, `paywallInfo` and `params` on a `custom_placement` event

## 1.2.2

### Enhancements

- Adds support for multiple paywall URLs, in case one CDN provider fails.
- `ActivityEncapsulatable` now uses a WeakReference instead of a reference
- SW-2900: Adds Superwall.instance.localeIdentifier as a convenience variable that you can use to dynamically update the locale used for evaluating rules and getting localized paywalls.
- SW-2919: Adds a `custom_placement` event that you can attach to any element in the paywall with a dictionary of parameters. When the element is tapped, the event will be tracked. The name of the placement can be used to trigger a paywall and its params used in audience filters.
- Adds support for bottom sheet presentation style (DRAWER), no animation style and default animation.
- Adds `build_id` and `cache_key` to `PaywallInfo`.
- SW-2917: Tracks a `config_attributes` event after calling `Superwall.configure`, which contains info about the configuration of the SDK. This gets tracked whenever you set the delegate.
- Adds in device attributes tracking after setting the interface style override.
- To comply with new Google Play Billing requirements we now avoid setting empty `offerToken` for one-time purchases

## 1.2.1

### Enhancements

- Adds the ability for the SDK to refresh the Superwall configuration every session start, subject to a feature flag.
- Tracks a `config_refresh` Superwall event when the configuration is refreshed.
- SW-2890: Adds `capabilities` to device attributes. This is a comma-separated list of capabilities the SDK has that you can target in audience filters. This release adds the `paywall_event_receiver` capability. This indicates that the paywall can receive transaction from the SDK.
- SW-2902: Adds `abandoned_product_id` to a `transaction_abandon` event to use in audience filters. You can use this to show a paywall if a user abandons the transaction for a specific product.

## 1.2.0

### Enhancements
- Adds DSL methods for configuring the SDK. You can now use a configuration block:
  ```kotlin
  fun Application.configureSuperwall(
        apiKey: String,
        configure: SuperwallBuilder.() -> Unit,
  )
  ```

This allows you to configure the SDK in a more idiomatic way:
  ```kotlin
     configureSuperwall(CONSTANT_API_KEY){
        options {
          logging {
            level = LogLevel.debug
          }
          paywalls {
            shouldPreload = false
          }
        }
    }
  ```

### Deprecations

This release includes multiple deprecations that will be removed in upcoming versions.
Most are internal and will not affect the public API, those that will are marked as such and a simple migration
path is provided. The notable ones in the public API are as follows:

- Deprecated `DebugViewControllerActivity` in favor of `DebugViewActivity`
- Deprecated `PaywallViewController` in favor of `PaywallView`
  - Deprecated belonging methods:
    - `viewWillAppear` in favor of `beforeViewCreated`
    - `viewDidAppear` in favor of `onViewCreated`
    - `viewWillDisappear` in favor of `beforeOnDestroy`
    - `viewDidDisappear` in favor of `destroyed`
    - `presentAlert` in favor of `showAlert`
- Deprecated `PaywallViewControllerDelegate` in favor of `PaywallViewCallback`
  - Deprecated belonging methods:
    -  `didFinish` in favor of `onFinished`
- Deprecated `PaywallViewControllerEventDelegate` in favor of `PaywallViewEventCallback`
  - Users might also note deprecation of `PaywallWebEvent.OpenedUrlInSafari` in favor of `PaywallWebEvent.OpenedUrlInChrome`
    -  `didFinish` in favor of `onFinished`

- In `Superwall`, the following methods were deprecated:
  - `Superwall.paywallViewController` in favor of `Superwall.paywallView`
  - `Superwall.eventDidOccur` argument `paywallViewController` in favor of `paywallView`
  - `Superwall.dismiss` in favor of `Superwall.presentPaywallView
  - `Superwall.presentPaywallViewController` in favor of `Superwall.presentPaywallView`
- Deprecated `Paywallmanager.getPaywallViewController` in favor of `PaywallManager.getPaywallView`
- Deprecated `DebugManager.viewController` in favor of `DebugManager.view`
- Deprecated `DebugViewController` in favor of `DebugView`
- Deprecated `LogScope.debugViewController` in favor of `LogScope.debugView`
- Deprecated `PaywallPresentationRequestStatus.NoPaywallViewController` in favor of `NoPaywallView`

## 1.1.9

### Deprecations

- Deprecated configuration method `Superwall.configure(applicationContext: Context, ...)` in favor of `Superwall.configure(applicationContext: Application, ...)` to enforce type safety. The rest of the method signature remains the same.

### Fixes

- SW-2878: and it's related leaks. The `PaywallViewController` was not being properly detached when activity was stopped, causing memory leaks.
- SW-2872: Fixes issue where `deviceAttributes` event and fetching would not await for IP geo to complete.
- Fixes issues on tablet devices where the paywall would close after rotation/configuration change.

## 1.1.8

### Enhancements

- SW-2859: Adds error message to `paywallWebviewLoad_fail`.
- SW-2866: Logs error when trying to purchase a product that has failed to load.
- SW-2869: Add `Reset` event to track when `Superwall.instance.reset` is called.
- SW-2867: Prevents Geo api from being called when app is in the background
- SW-2431: Improves coroutine scope usages & threading limits
- Toolchain and dependency updates

### Fixes

- SW-2863: Fixed a `NullPointerException` some users on Android 12 & 13 would experience when calling `configure`.

## 1.1.7

### Enhancements

- SW-2805: Exposes a `presentation` property on the `PaywallInfo` object. This contains information about the presentation of the paywall.
- SW-2855: Adds `restore_start`, `restore_complete`, and `restore_fail` events.

### Fixes

- SW-2854: Fixed issue where abandoning the transaction by pressing back would prevent the user from restarting the transaction.

## 1.1.6

### Enhancements

- SW-2833: Adds support for dark mode paywall background color.
-  Adds ability to target devices based on their IP address location. Use `device.ipRegion`, 
`device.ipRegionCode`, `device.ipCountry`, `device.ipCity`, `device.ipContinent`, or `device.ipTimezone`.
- Adds `event_name` to the event params for use with audience filters.

### Fixes

- Fixes issue with products whose labels weren't primary/secondary/tertiary.

## 1.1.5

### Fixes

- Fixes thread safety crash when multiple threads attempted to initialize the `JavaScriptSandbox`
  internally.

## 1.1.3

### Enhancements

- Tracks an `identity_alias` event whenever identify is called to alias Superwall's anonymous ID with a
developer provided id.
- Adds `setInterfaceStyle(interfaceStyle:)` which can be used to override the system interface style.
- Adds `device.interfaceStyleMode` to the device template, which can be `automatic` or `manual` if 
overriding the interface style.

### Fixes

- Uses `JavascriptSandbox` when available for filter expression evaluation on a background thread 
instead of running code on the main thread in a webview.
- Fixes crash where the loading spinner inside the `PaywallViewController` was being updated outside
  the main thread.

## 1.1.2

### Enhancements

- Updates build.gradle configuration which means we can now upload the SDK to maven central. You no 
longer need to specify our custom repo in your build.gradle to get our SDK and therefore installation 
should be easier.

### Fixes

- Fixes `ConcurrentModificationException` crash that sometimes happened when identifying a user.
- Fixes crash on purchasing a free trial when using `getPaywall`.

## 1.1.1

### Fixes

- Fixes an issue loading products with offers.

## 1.1.0

### Enhancements

- SW-2768: Adds `device.regionCode` and `device.preferredRegionCode`, which returns the `regionCode` 
of the locale. For example, if a locale is `en_GB`, the `regionCode` will be `GB`. You can use this
in the filters of your campaign.
- Adds support for unlimited products in a paywall.
- SW-2785: Adds internal feature flag to disable verbose events like `paywallResponseLoad_start`.

### Fixes

- SW-2732: User attributes weren't being sent on app open until identify was called. Now they are 
sent every time there's a new session.
- SW-2733: Fixes issue where the spinner would still show on a paywall if a user had previously
  purchased on it.
- SW-2744: Fixes issue where using the back button to dismiss a paywall presented via `getPaywall`
would call `didFinish` in the `PaywallViewControllerDelegate` with the incorrect values.
- Fixes issue where an invalid paywall background color would prevent the paywall from opening. If 
this happens, it will now default to white.
- SW-2748: Exposes `viewWillAppear`, `viewDidAppear`, `viewWillDisappear` and `viewDidDisappear` 
methods of `PaywallViewController` which you must call when using `getPaywall`.
- Stops `Superwall.configure` from being called multiple times.
- `getPresentationResult` now confirms assignments for holdouts.
- Gracefully handles unknown local notification types if new ones are added in the future.
- SW-2761: Fixes issue where "other" responses in paywall surveys weren't showing in the dashboard.

## 1.0.2

### Fixes

- Prevents a paywall from opening in a separate activity inside a task manager when using `taskAffinity` 
within your app.

## 1.0.1

### Fixes

- Fixes serialization of `feature_gating` in `SuperwallEvents`.
- Changes the product loading so that if preloading is enabled, it makes one API request to get all 
products available in paywalls. This results in fewer API requests. Also, it adds retry logic on failure. 
If billing isn't available on device, the `onError` handler will be called.

## 1.0.0

### Breaking Changes

- Changes the import path for the `LogScope`, and `LogLevel`.

### Fixes

- Fixes rare thread-safety crash when sending events back to Superwall's servers.
- Calls the `onError` presentation handler block when there's no activity to present a paywall on.
- Fixes issue where the wrong product may be presented to purchase if a free trial had already been 
used and you were letting Superwall handle purchases.
- Fixes `IllegalStateException` on Samsung devices when letting Superwall handle purchases.
- Keeps the text zoom of paywalls to 100% rather than respecting the accessibility settings text zoom,
which caused unexpected UI issues.
- Fixes rare `UninitializedPropertyAccessException` crash caused by a threading issue.
- Fixes crash when the user has disabled the Android System WebView.

## 1.0.0-alpha.45

### Fixes

- Fixes issue where the `paywallProductsLoad_fail` event wasn't correctly being logged. This is a
"soft fail", meaning that even though it gets logged, your paywall will still show. The error message
with the event has been updated to include all product subscription IDs that are failing to be retrieved.

## 1.0.0-alpha.44

### Fixes

- Fixes rare issue where paywall preloading was preventing paywalls from showing.

## 1.0.0-alpha.43

### Enhancements

- Adds `handleLog` to the `SuperwallDelegate`.

## 1.0.0-alpha.42

### Fixes

- Makes sure client apps use our proguard file.

## 1.0.0-alpha.41

### Fixes

- Removes need for `SCHEDULED_EXACT_ALARM` permission in manifest.

## 1.0.0-alpha.40

### Fixes

- Fixes issue presenting paywalls to users who had their device language set to Russian, Polish or 
Czech.

## 1.0.0-alpha.39

### Fixes

- Adds missing `presentationSourceType` to `PaywallInfo`.
- Fixes issue where the status bar color was always dark regardless of paywall color.
- Adds `TypeToken` to proguard rules to prevent r8 from 'optimizing' our code and causing a crash.

## 1.0.0-alpha.38

### Enhancements

- SW-2682: Adds `Superwall.instance.latestPaywallInfo`, which you can use to get the `PaywallInfo` of
the most recently presented view controller.
- SW-2683: Adds `Superwall.instance.isLoggedIn`, which you can use to check if the user is logged in.

### Fixes

- Removes use of `USE_EXACT_ALARM` permission that was getting apps rejected.
- Fixes issue with scheduling notifications. The paywall wasn't waiting to schedule notifications
  before dismissal so the permissions wasn't always showing.

## 1.0.0-alpha.37

### Enhancements

- SW-2684: Adds error logging if the `currentActivity` is `null` when trying to present a paywall.

### Fixes

- Fixes bug where paywalls might not present on first app install.
- Fixes bug where all `paywallResponseLoad_` events were being counted as `paywallResponseLoad_start`.
- Adds ProGuard rule to prevent `DefaultLifecycleObserver` from being removed.

## 1.0.0-alpha.36

### Enhancements

- Adds `X-Subscription-Status` header to all requests.
- Caches the last `subscriptionStatus`.
- Adds `subscriptionStatus_didChange` event that is fired whenever the subscription status changes.
- Calls the delegate method `subscriptionStatusDidChange` whenever the subscription status changes.
- SW-2676: Adds a completion block to the `configure` method.

### Fixes

- Fixes issue where the main thread was blocked when accessing some properties internally.
- SW-2679: Fixes issue where the `subscription_start` event was being fired even if a non-recurring product was
purchased.

## 1.0.0-alpha.35

### Fixes

- Fixes issue where `transaction_complete` events were being rejected by the server.

## 1.0.0-alpha.34

### Breaking Changes

- Changes `Superwall.instance.getUserAttributes()` to `Superwall.instance.userAttributes`.
- `SuperwallOptions.logging.logLevel` is now non-optional. Set it to `LogLevel.none` to prevent
logs from being printed to the console.

### Enhancements

- SW-2663: Adds `preloadAllPaywalls()` and `preloadPaywalls(eventNames:)` to be able to manually 
preload paywalls.
- SW-2665: Adds `Superwall.instance.userId` so you can access the current user's id.
- SW-2668: Adds `preferredLocale` and `preferredLanguageLocale` to the device attributes for use in rules.
- Adds `Superwall.instance.logLevel` as a convenience variable to set and get the log level.

### Fixes

- SW-2664: Fixes race condition between resetting and presenting paywalls.

## 1.0.0-alpha.33

### Fixes

- Fixes issue where a user would be asked to enable notifications even if there weren't any attached 
to the paywall.

## 1.0.0-alpha.32

### Enhancements

- SW-2214: Adds ability to use free trial notifications with a paywall.
- Adds `cancelAllScheduledNotifications()` to cancel any scheduled free trial notifications.
- SW-2640: Adds `computedPropertyRequests` to `PaywallInfo`.
- SW-2641: Makes `closeReason` in `PaywallInfo` non-optional.

### Fixes

- Fixes issue where thrown exceptions weren't always being caught.

## 1.0.0-alpha.31

### Enhancements

- SW-2638: Adds `Restored` to `PurchaseResult`.
- SW-2644: Adds `RestoreType` to `SuperwallEvent.TransactionRestore`.
- SW-2643: Makes `storePayment` non-optional for a `StoreTransaction`.
- SW-2642: Adds `productIdentifier` to `StorePayment`.

### Fixes

- SW-2635: Fixes crash that sometimes occurred if an app was trying to get Superwall's paywall 
configuration in the background.

## 1.0.0-alpha.30

### Enhancements

- SW-2154: The SDK now includes a paywall debugger, meaning you can scan the QR code of any paywall in the 
editor to preview it on device. You can change its localization, view product attributes, and view
the paywall with or without a trial.

### Fixes

- More bug fixes relating to the loading of products.

## 1.0.0-alpha.29

### Fixes

- SW-2631: Fixes issue where paywalls weren't showing if the products within them had a base plan or
offer ID set.

## 1.0.0-alpha.28

### Fixes

- SW-2615: Fixes crash on Android versions <8 when accessing the Android 8+ only class Period.
- SW-2616: Fixes crash where the `PaywallViewController` was sometimes being added to a new parent view before
being removed from it's existing parent view.

## 1.0.0-alpha.27

### Breaking Changes

- #SW-2218: Changes the `PurchaseController` purchase function to `purchase(activity:productDetails:basePlanId:offerId:)`. 
This adds support for purchasing offers and base plans.

### Enhancements

- #SW-2600: Backport device attributes
- Adds support for localized paywalls.
- Paywalls are only preloaded if their associated rules can match.
- Adds status bar to full screen paywalls.

### Fixes

- Fixes issue where holdouts were still matching even if the limit set for their corresponding rules were exceeded.
- #SW-2584: Fixes issue where prices with non-terminating decimals were causing products to fail to load.

## 1.0.0-alpha.26

### Fixes
- Additional fixes to make Google billing more robust.
- Fixes an issue that causes `transaction_complete` events to fail.

## 1.0.0-alpha.25

### Fixes 

- Fixes [Google Billing Crash on Samsung devices](https://community.revenuecat.com/sdks-51/how-to-fix-crash-too-many-bind-requests-999-for-service-intent-inappbillingservice-3317). 

## 1.0.0-alpha.24

### Fixes

- Fixes an issue that could cause "n/a" to be displayed on a paywall in place of the proper subscription period string.

## 1.0.0-alpha.23

### Fixes

- Fixes an issue where calling `identify` right after `configure` would hang b/c network requests need to access the user id to add to headers. 
- Fixes a potential crash when loading data from disk 

## 1.0.0-alpha.22

### Fixes

- Fixes threading issue

## 1.0.0-alpha.21

### Fixes

- Changes Activity to AppCompatActivity

## 1.0.0-alpha.20

### Enhancements

### Fixes

- Fixes `app_open` race condition
- Prevents calling purchase twice
- Disables interactivity during purchase

## 1.0.0-alpha.19

### Fixes

- Fixes `app_launch` event not triggering

## 1.0.0-alpha.18

### Enhancements

- Adds the ability to provide an `ActivityProvider` when configuring the SDK. This is an interface 
containing the function `getCurrentActivity()`, which Superwall will use to present paywalls from. 
You would typically conform an `ActivityLifecycleTracker` to this interface.

### Fixes

- Fixes a crash when storing a `List` to user attributes and if that List or a Map had a null value.

## 1.0.0-alpha.17

### Enhancements

- Adds automatic purchase controller
- Improves memory handling for webviews
- Hides the loading indicator on a paywall if transactionBackgroundView is set to NONE

## 1.0.0-alpha.14

### Enhancements

- Adds `trigger_session_id` to Superwall Events.
- Resets the scroll position of the paywall on close.

### Fixes

- Fixes issue where an invalid currency code on a device would crash the app when trying to retrieve products.

## 1.0.0-alpha.13

### Fixes

- Fixes concurrency issues when setting and retrieving values like the appUserId and seed.

## 1.0.0-alpha.11

### Fixes

- Can now use both non-recurring products and subscription products in paywalls.
- Fixes a crash issue that was caused by a lazy variable being accessed before it was initialized.
