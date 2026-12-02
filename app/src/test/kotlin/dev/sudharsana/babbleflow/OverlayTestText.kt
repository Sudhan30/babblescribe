package dev.sudharsana.babbleflow

/** Stands in for `Context.getString` in pure overlay tests; the real strings are covered by `check_locales.py` and lint. */
internal val overlayTestText: (Int) -> String = { "string#$it" }
