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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("debug") // CI-only synthetic host, never a real product
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Instrumentation APK only: the Error Prone compile-time meta-annotation references a compiler enum.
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
    implementation("androidx.activity:activity-compose:1.13.1")
    // AGP locks the instrumentation runtime to the tested host. JUnit 1.3.0 requires
    // concurrent-futures 1.2.0; align the synthetic host instead of overriding the lock.
    implementation("androidx.concurrent:concurrent-futures:1.2.0")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3:1.6.0-alpha03")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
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
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyTransitiveNetworkCore) }

// Resolve both real runtime classpaths before starting the expensive emulator smoke.
// This catches strict tested-APK locks conflicting with instrumentation dependencies.
val verifySmokeTestDependencyParity = tasks.register("verifySmokeTestDependencyParity") {
    doLast {
        listOf("releaseRuntimeClasspath", "releaseAndroidTestRuntimeClasspath").forEach { name ->
            val runtime = configurations.getByName(name)
            val graph = runtime.incoming.resolutionResult
            val unresolved = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.UnresolvedDependencyResult>()
            check(unresolved.isEmpty()) { "$name has unresolved dependencies: ${unresolved.map { it.requested.displayName }}" }
            val futures = graph.allComponents
                .mapNotNull { it.moduleVersion }
                .filter { it.group == "androidx.concurrent" && it.name == "concurrent-futures" }
                .map { it.version }.distinct()
            check(futures == listOf("1.2.0")) {
                "$name must resolve androidx.concurrent:concurrent-futures:1.2.0; selected $futures"
            }
        }
    }
}
