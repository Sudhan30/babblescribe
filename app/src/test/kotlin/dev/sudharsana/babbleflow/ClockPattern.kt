package dev.sudharsana.babbleflow

import org.junit.Assert.assertTrue

/** The time of day as the phone's own style may show it: "14:02" or "2:02 PM" (the space before AM or PM may be a narrow no break space). */
internal fun clockPattern(hour: Int, minute: Int): String =
    "(?:%02d:%02d|%d:%02d[\\s  ]?[AP]M)".format(hour, minute, if (hour % 12 == 0) 12 else hour % 12, minute)

/** Asserts [actual] is [before], the clock of [hour]:[minute], then [after]. */
internal fun assertClockLine(before: String, hour: Int, minute: Int, after: String, actual: String) {
    val regex = Regex(Regex.escape(before) + clockPattern(hour, minute) + Regex.escape(after))
    assertTrue("Expected \"$before<$hour:$minute>$after\" but was \"$actual\"", regex.matches(actual))
}
