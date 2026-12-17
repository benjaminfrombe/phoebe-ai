plugins {
    id("phoebe.data")
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(project(":core:platform"))
                implementation(project(":data:network"))
                implementation(project(":data:settings"))
                implementation(project(":data:providers:plex"))
                implementation(project(":data:session"))
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.serialization.json)
            }
        }
        commonTest {
            kotlin.srcDir("$rootDir/test-support/network/kotlin")
            kotlin.srcDir("$rootDir/test-support/plex/kotlin")
            dependencies {
                implementation(project(":data:providers:plex"))
                implementation(project(":data:session"))
                implementation(libs.coroutines.test)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.client.mock)
                implementation(libs.ktor.serialization.json)
            }
        }
        desktopTest {
            kotlin.srcDir("$rootDir/test-support/database/desktop/kotlin")
            dependencies {
                implementation(project(":data:settings"))
                implementation(project(":data:database"))
                implementation(libs.sqldelight.sqlite.driver)
            }
        }
    }
}
