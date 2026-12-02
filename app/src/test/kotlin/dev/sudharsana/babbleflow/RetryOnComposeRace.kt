package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.util.concurrent.TimeUnit
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * A compose rule that runs the whole test again, on a fresh rule, activity and composition, when it hits the Compose test race described below. At most [attempts] runs.
 *
 * Use it as `@get:Rule val retrying = RetryOnComposeRace()` and read `retrying.compose` where a test used `compose`. A plain retry rule around
 * one `createAndroidComposeRule` cannot work: Compose allows one `runTest` per rule instance, so each attempt needs its own.
 *
 * Why this exists: under heavy CPU contention (the single CI runner) about 1 test in 150 of the screens that load a result off the main thread
 * never shows it. The load finished and the state was assigned (the worker threads are idle, a forced `waitForIdle` returns, the wait does not
 * come true even after 60 seconds), and the tree still shows the old state. The same suite never fails on an idle machine. That points at a Compose
 * and Robolectric looper race, not product code. The other face of it is a `CalledFromWrongThreadException` out of
 * `Recomposer.runRecomposeAndApplyChanges` with a `DefaultDispatcher` worker as the caller (seen in `SnippetsScreenTest`): the test's
 * `ApplyingContinuationInterceptor` runs the recomposition on whichever thread resumed the composition coroutine, so a result that finished on an
 * IO worker can recompose, and touch views, off the main thread. The rule is built from the v2 `createAndroidComposeRule` (a standard test dispatcher that hands every resume back to the test thread), the same fix as the other UI tests; the retry stays as a net. It catches ONLY those two, so an assertion failure, a crash or a wrong value
 * still fails at once. The test must reset its own fields in `@Before`, because the instance is reused.
 */
class RetryOnComposeRace(private val attempts: Int = 3) : TestRule {
    var compose: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity> = createAndroidComposeRule()
        private set

    init {
        // Compose's waitForIdle gives up after Espresso's 60 s master policy, so it is lifted to 120 s (three attempts must still fit the Gradle test task timeout). A starved runner (load 20 to 40 on 16 cores) can pass that with nothing wrong.
        // Espresso is only a runtime dependency here, so set the policies by reflection.
        runCatching {
            val policies = Class.forName("androidx.test.espresso.IdlingPolicies")
            for (name in listOf("setMasterPolicyTimeout", "setIdlingResourceTimeout")) policies.getMethod(name, Long::class.javaPrimitiveType, TimeUnit::class.java).invoke(null, 120L, TimeUnit.SECONDS)
        }
    }

    override fun apply(base: Statement, description: Description) = object : Statement() {
        override fun evaluate() {
            var last: Throwable? = null
            repeat(attempts) { attempt ->
                if (attempt > 0) compose = createAndroidComposeRule()
                try {
                    compose.apply(base, description).evaluate()
                    return
                } catch (race: Throwable) {
                    if (race !is ComposeTimeoutException && race.javaClass.simpleName !in RACES && !composePrecondition(race)) throw race
                    last = race
                    System.err.println("RETRY ${description.displayName}: attempt ${attempt + 1} of $attempts hit ${race::class.simpleName}\n" + race.stackTrace.take(25).joinToString("\n") { "    at $it" })
                }
            }
            throw last!!
        }
    }

    private companion object {
        /** A Compose internal `checkPrecondition` that threw an `IllegalStateException` (top frame in `InlineClassHelper`), never one thrown by our own code. */
        fun composePrecondition(e: Throwable) = e is IllegalStateException && e.stackTrace.firstOrNull()?.className?.startsWith("androidx.compose.") == true &&
            e.stackTrace.first().className.contains("InlineClassHelper")

        /** `CalledFromWrongThreadException` and Espresso's `AppNotIdleException` (a starved machine never reached idle) are the same load family. */
        val RACES = setOf("CalledFromWrongThreadException", "AppNotIdleException")
    }
}
