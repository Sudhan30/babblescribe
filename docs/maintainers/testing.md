# Testing notes

The commands are in `AGENTS.md` (Build and test) and `CONTRIBUTING.md` (Test). This page holds what is easy to trip over.

## Rules that save time

* Name the flavor: `:app:testOssDebugUnitTest` or `:app:testPlayDebugUnitTest`. The unqualified task is ambiguous. A test that needs a plain HTTP server belongs in `app/src/testOss`.
* Tests are JVM tests under Robolectric. The default Android version is set in `app/src/test/resources/robolectric.properties`.
* Robolectric's main looper is paused. In a Compose UI test, wait with `waitUntilIdling` from `ComposeWaits.kt`, never plain `compose.waitUntil`, or work that finishes on another thread never reaches the screen. Its default budget is `WAIT_MILLIS` (20 seconds). A wait that passes returns at once, so a large budget costs nothing.
* A test class that pins an Android version other than 35 must declare native graphics. `RobolectricGraphicsModeGuardTest` fails otherwise: the legacy path leaves a shared jar open, and a later native graphics test in the same test JVM fails. Which JVM a class lands in depends on how many classes exist (`forkEvery` in `app/build.gradle.kts`), so an unrelated new test class can expose the problem.
* Prove a new test can fail: break the code it guards, watch the test fail, put the code back, and say so in the pull request.

## Tests that fail only under load

These tests fail on a busy machine and not on an idle one. To reproduce, run the suite next to sixteen busy loops (`yes > /dev/null`) and stop them by exact process id afterwards.

* A result that loads on another thread can reach the screen only after the test idles the main looper. Wait with `waitUntilIdling` and scroll the row into view before you assert on it.
* A test that reads a database from the test thread while the code under test deletes on its own thread can hit `SQLiteException`. Wait on a mark the code sets when it is done, then read.
* An assertion straight after `waitForIdle()` that needs the main looper idled can fail. Idle the looper first, and make values shared across threads visible (volatile or atomic).
* A remaining Compose and Robolectric race shows in about one test in 150 under load: a result was assigned, the worker threads are idle, and the tree never shows it. Waiting longer, `waitForIdle`, `idleFor` and `sendApplyNotifications` do not help. Screen tests that were seen to hit it use the rule `RetryOnComposeRace` (find them with `git grep RetryOnComposeRace`). The rule reruns a test on a fresh compose rule only for four signatures: a Compose wait timeout, `CalledFromWrongThreadException`, Espresso's `AppNotIdleException`, and a Compose internal precondition `IllegalStateException` (top frame in `InlineClassHelper`). It prints the stack of each retry to the error stream. Add it to another test only after you see one of these signatures with idle `DefaultDispatcher` workers in the dump, never to hide a failed assertion.

## When a CI job runs out of memory

Check the heap settings in `gradle.properties` first (the Gradle daemon and the Kotlin compile daemon have separate limits and the file says why), then the test task settings in `app/build.gradle.kts` (heap size, `forkEvery`, timeout).

## Screens and layout

`CONTRIBUTING.md` describes the layout audit, the touch target sweep, the common task taps and the wording test, and how to keep the audit walk in step with the screens. Review pictures come from `scripts/render_review.sh`; they are renders, not phone evidence.
