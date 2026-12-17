package com.phoebe.app.ai

/** AI smoke is not triggered on wasm (no-op). */
actual fun aiSmokeConfigText(): String? = null

actual fun aiSmokeEmit(line: String) {
    println(line)
}
