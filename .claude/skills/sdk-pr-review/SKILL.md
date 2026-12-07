---
name: sdk-pr-review
description: What to check when reviewing a Superwall-Android change - actors used where the area has an actor, no lock or atomic workarounds, Either for fallible work, failures actually handled, logs kept small, main thread used with care. Use when asked to review or check a PR, a branch or a diff in this repo, or when a change "doesn't follow our standards".
---

# Superwall-Android review checklist

Check the diff against each section. Report every violation with file and line, the class it
falls in, the concrete failure it causes, and what it should be instead. Most severe first.

## 1. Actors are used where the area has an actor

These managers keep their state in a `SequentialActor`
(`superwall/src/main/java/com/superwall/sdk/misc/primitives/`): identity, config, ad consent,
billing connection, device IP, MMP attribution, paywall cache. A change in or around one of them
must go through it.

- State is changed by a `Reducer` (`Updates`), from a `TypedAction` (`Actions`) on the queue.
- Anything the manager's behaviour depends on (a counter, a flag, "in flight", "awaiting X") is
  a field of its state class, not a property on the manager or its context.
- A decision that two callers can race for is made inside an action, not on the caller's thread.
- Long work is in `sideEffect { }` and reports back with `effect(Action)`. The action re-checks
  the state when it runs.
- A caller that needs a transition to have happened waits on state (`immediateUntil`,
  `actor.state.first { }`) and is `suspend`.
- An action that can be queued several times for one event carries what it answers, and does
  nothing if the state has moved past it.
- Reducers are total: applied to a state they don't concern, they return it unchanged.
- If develop already moved this area onto an actor, the change must not bring the old shape back.

## 2. No workarounds with locks and primitives

Find every new one:

```bash
git diff origin/develop...HEAD -- superwall/src/main \
  | grep -nE '^\+.*(synchronized|Mutex|Lock\b|Lock\(|Atomic[A-Z]|@Volatile|Semaphore|CountDownLatch|runBlocking|Thread\.sleep)'
```

Classify each hit as one of these, and say which in the report:

| Class | What it looks like | Verdict |
|---|---|---|
| **A. Bypasses an actor** | A lock, claim flag or atomic guarding state that an actor owns; `actor.update` from a caller after reading `actor.state.value` | Violation. Move the decision into an action. |
| **B. State outside the state** | `AtomicInteger`/`AtomicBoolean`/`@Volatile var` on an actor-backed manager or its context | Violation. Make it a state field with a reducer. |
| **C. Sync facade** | Flipping state inline, or `runBlocking`, so a function can return a result without suspending | Violation. Make it `suspend` and wait on state. |
| **D. No actor here** | A lock or atomic in code that has no actor (WebView message handler, `RequestExecutor`) | Allowed if small. Check that every read and write of the guarded fields is inside the same lock, and whether an existing state holder could carry the value instead. |
| **E. Local** | A counter or cell that lives inside one function and is captured by its own callbacks | Fine. |

A and B are the ones contributors reach for. A comment explaining why the lock is safe does not
change the class.

## 3. Fallible work returns `Either`

`Either<T, E : Throwable>` is in `misc/Either.kt` (`then`, `thenIf`, `map`, `flatMap`, `fold`,
`onError`, `asEither`, `eitherWithTimeout`).

- Network, storage, billing and decoding calls return `Either`, not a nullable, a thrown
  exception or a `Boolean`.
- Results are chained with `then`/`map`/`flatMap` and ended with `fold` or `onError`. Flag
  `getSuccess()!!`, `unwrap()` outside tests, and `as Either.Success` casts.
- A `try`/`catch` around a call that already returns `Either` is suspect: either the callee throws
  when it shouldn't, or the catch is dead.
- Errors are typed. Flag a specific failure collapsed into `NetworkError.Unknown` or a bare
  `Exception("...")` when a case for it exists or should.
- A blanket `catch (e: Throwable)` rethrows `CancellationException` first.

## 4. Failures are handled, not just caught

For each failure path in the diff, answer: what state is the SDK in afterwards, and who finds out?

- No empty `catch`, no `catch` that only logs when the caller is waiting on a result.
- No `printStackTrace()` in new code. Use `Logger.debug(..., error = e)`.
- Unexpected failures inside the SDK go through `withErrorTracking { }` / `trackError`.
- A failed step leaves state consistent: an in-flight flag is cleared in `finally`, a state
  machine doesn't stay in `Retrieving`/`refreshing`, a waiter is resumed.
- The caller hears about it: the `Either` is returned, the handler gets `onError`, or the
  failure event is tracked. A paywall request never hangs on a failure.
- Retries are bounded, and something that can't succeed on retry (4xx, undecodable body) isn't retried.
- Timeouts cancel the work they gave up on, or say why it is left running.
- Teardown paths are guarded: nothing is sent to a destroyed WebView or a dead renderer.

## 5. Logs are small and safe

Every log line reaches `SuperwallDelegate.handleLog` at every level, in the app's process.

- No whole objects in `message` or `info`: no `Config`, `Paywall`, response bodies, HTML,
  template or base64 payloads, full attribute maps, or `toString()` of a state class. Log an id,
  a count or a name.
- No event parameters, user attributes, stored values, tokens or API keys.
- Nothing logged per item in a loop, per retry tick or per WebView message at `info` or above.
  One line for the batch.
- The same failure isn't logged at every layer it passes through. Log where it is handled.
- Level fits: `error` for things the developer must act on, `debug` for flow.
- The message is one short sentence; details go in `info`, the throwable in `error`.

## 6. Main thread is used with care

- No network, disk, billing or JSON work on `Dispatchers.Main`, and no `runBlocking` on it.
- WebView and view calls happen on main, and check the view is still alive first.
- Callbacks into the app (delegate, handlers, completion blocks) arrive on the thread the public
  API documents, consistently on success and failure.
- New work in `configure`, `Application.onCreate` paths or lifecycle callbacks is launched, not run inline.

## Also check

- **Public API**: no new `Context` parameters, no method added to a public interface, additive
  changes only; only this change's lines of `superwall/api/superwall.api` are committed.
- **Upgrades**: changed storage keys, attribute keys, event params or headers say what an
  existing install does after updating.
- **Tests**: each fix has a test that fails without it; new reducers have reducer tests; actor
  tests wait for state instead of reading it straight after a call.
