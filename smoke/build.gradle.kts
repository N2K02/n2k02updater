import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "dev.n2k02.updater.smoke"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.n2k02.updater.smoke"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.gradleProperty("smokeVersion").orElse("1").get().toInt()
        versionName = versionCode.toString()
        testInstrumentationRunner = "dev.n2k02.updater.smoke.ArneUpdaterSmokeInstrumentation"
    }
    buildFeatures { compose = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("debug") // CI-only synthetic host, never a real product
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Keep the platform-only instrumentation entry point in the minified test APK.
            testProguardFiles("instrumentation-r8.pro")
        }
    }
    testBuildType = "release"
    sourceSets.getByName("main").res.srcDir(layout.buildDirectory.dir("generated/arneSmokeRes").get().asFile)
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    // Resolve the staged Maven package, not the updater project directly. This proves its POM and
    // module metadata expose the dependency needed by independent Android consumers.
    implementation("dev.n2k02:updater:" + providers.gradleProperty("updaterVersion").orElse("0.1.0-ci").get())
    implementation("dev.n2k02:theme:0.1.0-exp-bbf520932885") { version { strictly("0.1.0-exp-bbf520932885") } }
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3:1.6.0-alpha03")
}

val verifyTransitiveNetworkCore = tasks.register("verifyTransitiveNetworkCore") {
    doLast {
        val selected = configurations.getByName("releaseRuntimeClasspath").incoming.resolutionResult
            .allComponents.mapNotNull { it.moduleVersion }
            .filter { it.group == "dev.n2k02" && it.name == "networkcore" }
            .map { it.version }.distinct()
        check(selected == listOf(providers.gradleProperty("networkCoreVersion").get())) {
            "Updater published package must transitively resolve the exact verified core: $selected"
        }
    }
}
val verifySmokeTheme = tasks.register("verifySmokeTheme") {
    doLast {
        val exact = "0.1.0-exp-bbf520932885"
        val graph = configurations.getByName("releaseRuntimeClasspath").incoming.resolutionResult
            .allComponents.mapNotNull { it.moduleVersion }.filter { it.group == "dev.n2k02" && it.name == "theme" }
            .map { it.version }.distinct()
        check(graph == listOf(exact))
        val aar = configurations.detachedConfiguration(dependencies.create("dev.n2k02:theme:$exact@aar"))
            .apply { isTransitive = false }.singleFile
        val digest = MessageDigest.getInstance("SHA-256").digest(aar.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(digest == "dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812")
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyTransitiveNetworkCore, verifySmokeTheme) }

// Validate both resolved graphs and prohibit an accidental AndroidX/JUnit test runner.
// The platform probe needs only android.app.Instrumentation and the actual signed host.
val verifySmokeTestDependencyParity = tasks.register("verifySmokeTestDependencyParity") {
    doLast {
        listOf("releaseRuntimeClasspath", "releaseAndroidTestRuntimeClasspath").forEach { name ->
            val graph = configurations.getByName(name).incoming.resolutionResult
            val unresolved = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.UnresolvedDependencyResult>()
            check(unresolved.isEmpty()) { "$name has unresolved dependencies: ${unresolved.map { it.requested.displayName }}" }
            if (name == "releaseAndroidTestRuntimeClasspath") {
                val unwanted = graph.allComponents.mapNotNull { it.moduleVersion }.filter {
                    it.group.startsWith("androidx.test") ||
                        (it.group == "androidx.compose.ui" && it.name.startsWith("ui-test"))
                }
                check(unwanted.isEmpty()) { "Platform instrumentation must not acquire AndroidX test runners: $unwanted" }
            }
        }
    }
}
