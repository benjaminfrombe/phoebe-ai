plugins {
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidKotlinMultiplatformLibrary) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.metro) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.sentryJvm) apply false
}

// The Compose Multiplatform resource generator builds the generated `Res` accessor package as
// "{group}.{module}.generated.resources". With no explicit group, Gradle computes each
// project's group as rootProject.name + intermediate path segments (excluding the leaf), so
// renaming the root project to "phoebe-ai" rewrote every `import phoebe.*.generated.resources`
// into `phoebe_ai.*` and broke compilation across ui:core, feature:* and composeApp
// (JetBrains/compose-multiplatform#4320). Replicate Gradle's natural grouping but anchor it to
// the historical "phoebe" base instead of rootProject.name. Nothing in this repo publishes to
// Maven, so group has no other effect.
subprojects {
    val intermediateSegments = path
        .split(":")
        .drop(1)
        .dropLast(1)
    group = if (intermediateSegments.isEmpty()) {
        "phoebe"
    } else {
        "phoebe." + intermediateSegments.joinToString(".") { it.replace(Regex("[^A-Za-z0-9_]"), "_") }
    }
}

// Coil 3.5.0 follows the latest stable Compose release and publishes its
// Skiko dependency as 0.144.6. Compose 1.12.0 uses 0.150.1, so rewrite only
// Coil's metadata to the version already selected by the Compose dependency graph.
allprojects {
    dependencies {
        components {
            all {
                if (id.group == "io.coil-kt.coil3") {
                    allVariants {
                        withDependencies {
                            val replacedSkikoDependency = removeAll {
                                it.group == "org.jetbrains.skiko" && it.name == "skiko"
                            }
                            if (replacedSkikoDependency) {
                                add("org.jetbrains.skiko:skiko:${libs.versions.skiko.get()}")
                            }
                        }
                    }
                }
            }
        }
    }
}
