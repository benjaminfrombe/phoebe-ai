@file:OptIn(ExperimentalForeignApi::class)

package com.phoebe.app.ai

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.posix.fflush
import platform.posix.stdout

private const val AiSmokeArgPrefix = "--phoebe-ai-smoke="

actual fun aiSmokeConfigText(): String? {
    val rawPath = NSProcessInfo.processInfo.arguments
        .filterIsInstance<String>()
        .firstOrNull { it.startsWith(AiSmokeArgPrefix) }
        ?.removePrefix(AiSmokeArgPrefix)
        ?: return null
    val path = rawPath.removePrefix("file://")
    val data = NSData.dataWithContentsOfFile(path) ?: return null
    return NSString.create(data, NSUTF8StringEncoding)?.toString()
}

actual fun aiSmokeEmit(line: String) {
    println(line)
    fflush(stdout)
}
