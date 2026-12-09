package dev.sudharsana.babbleflow

import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment

/**
 * Gives a test a clean usage log and sink, and leaves none behind.
 *
 * [UsageSinks] is a process wide singleton: the first application of a Robolectric sandbox builds it, from a startup thread, bound to that test's
 * database and preferences, and it then outlives the test for the rest of the JVM. A test that renders usage data or reads the log by its default
 * handle would otherwise see rows a test before it recorded, or write into a dead test's preferences. This waits for the application's own startup
 * work first ([awaitStartupStamp]), so that thread cannot build a sink after the reset, then forgets the handles before and after the test.
 */
class CleanUsageSinkRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            // A failed wait throws here, before the body runs: a TestWatcher would collect it and run the body anyway, racing the live threads.
            awaitStartupStamp(RuntimeEnvironment.getApplication())
            UsageSinks.resetForTest()
            try { base.evaluate() } finally { UsageSinks.resetForTest() }
        }
    }
}
