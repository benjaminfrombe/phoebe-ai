package com.phoebe.app.ai

import java.io.File

actual fun aiSmokeConfigText(): String? {
    val path = System.getenv("PHOEBE_AI_SMOKE_CONFIG")
        ?: System.getProperty("phoebe.aiSmokeConfig")
        ?: return null
    if (path.isBlank()) return null
    return runCatching { File(path).readText() }.getOrNull()
}

actual fun aiSmokeEmit(line: String) {
    println(line)
    System.out.flush()
}
