plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
}

tasks.register("gate") {
    group = "verification"
    description = "Run tests and assemble the LSPosed module"
    dependsOn(":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleDebug")
}

