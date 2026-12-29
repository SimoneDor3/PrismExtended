// Security: the Android Gradle plugin's own classpath (below) still asks for libraries with
// published advisories. Keep them on patched releases; this only affects the build, not the app.
buildscript {
    configurations.classpath {
        resolutionStrategy {
            force(
                "org.bouncycastle:bcprov-jdk18on:1.85",
                "org.bouncycastle:bcpkix-jdk18on:1.85",
                "org.bouncycastle:bcutil-jdk18on:1.85",
                "org.jdom:jdom2:2.0.6.1",
                "org.bitbucket.b_c:jose4j:0.9.6",
                "com.google.guava:guava:33.7.2-jre",
                "org.apache.commons:commons-lang3:3.18.0",
                "org.apache.httpcomponents:httpclient:4.5.14",
            )
        }
    }
}

plugins {
    id("com.android.application") version "9.4.1" apply false
    // :baselineprofile (1.7.4): scripted journeys through Prism that write its baseline profile and time its frames.
    id("com.android.test") version "9.4.1" apply false
    id("androidx.baselineprofile") version "1.5.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
    // :core (1.9.0 desktop plan, D1): the plain Kotlin/JVM engine both the phone app and the desktop app build on.
    id("org.jetbrains.kotlin.jvm") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.20" apply false
    id("com.google.devtools.ksp") version "2.3.12" apply false
    id("androidx.room") version "2.8.5" apply false
}

// The same for the project's own dependency graphs (app runtime, unit tests, KSP, benchmark): the
// test frameworks and benchmarks still ask for older releases. Guava ships Android and JVM flavours
// under the same coordinates; Android builds keep the Android one so the app gets what AndroidX expects.
allprojects {
    configurations.configureEach {
        if (!isCanBeResolved) return@configureEach
        val config = this
        // Decided when the graph is resolved, once the Android Gradle plugin has set the attributes.
        resolutionStrategy.eachDependency {
            if (requested.group == "com.google.guava" && requested.name == "guava") {
                val jvmEnvironment = config.attributes.getAttribute(
                    org.gradle.api.attributes.java.TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
                )
                val androidClasspath = jvmEnvironment?.name == "android" &&
                    !config.name.contains("UnitTest", ignoreCase = true) &&
                    !config.name.contains("ksp", ignoreCase = true)
                useVersion(if (androidClasspath) "33.7.2-android" else "33.7.2-jre")
            }
        }
        resolutionStrategy.force(
            "org.bouncycastle:bcprov-jdk18on:1.85",
            "org.bouncycastle:bcpkix-jdk18on:1.85",
            "org.bouncycastle:bcutil-jdk18on:1.85",
            "org.jdom:jdom2:2.0.6.1",
            "org.bitbucket.b_c:jose4j:0.9.6",
            "org.apache.commons:commons-lang3:3.18.0",
            "org.apache.httpcomponents:httpclient:4.5.14",
            "com.squareup.wire:wire-runtime:6.4.5",
            "com.squareup.wire:wire-runtime-jvm:6.4.5",
        )
    }
}
