package com.phoebe.app.ai

/** AI smoke is not triggered on Android (no-op). */
actual fun aiSmokeConfigText(): String? = null

actual fun aiSmokeEmit(line: String) {
    println(line)
}
