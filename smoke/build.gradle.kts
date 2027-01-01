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

// Keep the published updater's full dependency by default. Updater-only hosts
// explicitly substitute the identical-release slim module; no pickFirst or
// class exclusions may hide a mixed engine graph.
val coreProfile = providers.gradleProperty("smokeCoreProfile").orElse("full").get()
require(coreProfile in setOf("full", "slim")) { "Unknown NetworkCore profile: $coreProfile" }
val exactCoreVersion = providers.gradleProperty("networkCoreVersion").get()
val expectedCoreModule = if (coreProfile == "slim") "networkcore-updater" else "networkcore"
if (coreProfile == "slim") {
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            substitute(module("dev.n2k02:networkcore:$exactCoreVersion"))
                .using(module("dev.n2k02:networkcore-updater:$exactCoreVersion"))
                .because("Updater-only host uses the verified six-symbol native profile")
        }
    }
}

val verifyTransitiveNetworkCore = tasks.register("verifyTransitiveNetworkCore") {
    doLast {
        val coreModules = setOf("networkcore", "networkcore-updater")
        for (name in listOf("releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val graph = configurations.getByName(name).incoming.resolutionResult
            val unresolved = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.UnresolvedDependencyResult>()
            check(unresolved.isEmpty()) { "$name has unresolved dependencies: ${unresolved.map { it.requested.displayName }}" }
            val selected = graph.allComponents.mapNotNull { it.moduleVersion }
                .filter { it.group == "dev.n2k02" && it.name in coreModules }
                .map { it.name to it.version }.distinct()
            // Updater's implementation dependency may be hidden on the consumer compile
            // classpath. Runtime must always contain exactly one verified core.
            check(selected == listOf(expectedCoreModule to exactCoreVersion) ||
                (name == "releaseCompileClasspath" && selected.isEmpty())) {
                "$name must not mix or select unverified core modules: $selected"
            }
            if (name == "releaseRuntimeClasspath") {
                val edges = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .filter { edge -> edge.from.moduleVersion?.let { it.group == "dev.n2k02" && it.name == "updater" } == true }
                    .filter { (it.requested as? org.gradle.api.artifacts.component.ModuleComponentSelector)?.let { req ->
                        req.group == "dev.n2k02" && req.module == "networkcore" && req.version == exactCoreVersion
                    } == true }
                check(edges.isNotEmpty() && edges.all {
                    it.selected.moduleVersion?.let { m -> m.group == "dev.n2k02" && m.name == expectedCoreModule && m.version == exactCoreVersion } == true
                }) { "Updater must resolve its exact published core dependency" }
            }
        }
        val shaProperty = if (coreProfile == "slim") "networkCoreSlimSha256" else "networkCoreSha256"
        val aar = configurations.detachedConfiguration(
            dependencies.create("dev.n2k02:$expectedCoreModule:$exactCoreVersion@aar")
        ).apply { isTransitive = false }.singleFile
        val actual = MessageDigest.getInstance("SHA-256").digest(aar.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(actual == providers.gradleProperty(shaProperty).get()) { "Unexpected $coreProfile core AAR checksum" }
        println("Verified consumer core profile=$coreProfile coordinate=$expectedCoreModule:$exactCoreVersion")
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
