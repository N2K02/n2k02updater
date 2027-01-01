import java.security.MessageDigest
import org.gradle.api.tasks.bundling.AbstractArchiveTask

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
}
val generatedMetadataJni = layout.buildDirectory.dir("generated/metadata-jni")

android {
    namespace = "dev.n2k02.updater"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    sourceSets.getByName("main").jniLibs.srcDir(generatedMetadataJni.get().asFile)
    buildFeatures { compose = true; aidl = true }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    publishing { singleVariant("release") { withSourcesJar() } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val networkCoreVersion = providers.gradleProperty("networkCoreVersion").get()
val networkCoreSha256 = providers.gradleProperty("networkCoreSha256").get()

dependencies {
    implementation("dev.n2k02:networkcore:$networkCoreVersion")
    // Official Shizuku bridge; consumers declare exactly one compatible provider.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.lifecycle:lifecycle-runtime:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.core:core:1.20.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.json:json:20261213")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3:1.6.0-alpha03")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = "dev.n2k02"
                artifactId = "updater"
                version = providers.gradleProperty("updaterVersion").orElse("0.1.0-SNAPSHOT").get()
                from(components["release"])
            }
        }
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/N2K02/n2k02updater")
                credentials {
                    username = providers.environmentVariable("GITHUB_ACTOR").orNull
                    password = providers.environmentVariable("GITHUB_TOKEN").orNull
                }
            }
        }
    }
}

// Expressive APIs are binary-sensitive. Verify both library variants without forcing
// downstream consumers to our pin; the host APK must verify its own resolved graph.
val verifyComposeMaterial3RuntimeAbi = tasks.register("verifyComposeMaterial3RuntimeAbi") {
    group = "verification"
    description = "Verify the tested Material3 ABI in compile and runtime classpaths."
    doLast {
        val expected = "1.6.0-alpha03"
        listOf("debugCompileClasspath", "debugRuntimeClasspath",
            "releaseCompileClasspath", "releaseRuntimeClasspath").forEach { name ->
            val selected = configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }
                .filter { it.group == "androidx.compose.material3" &&
                    it.name in setOf("material3", "material3-android") }
                .map { it.version }.distinct()
            check(selected == listOf(expected)) {
                "$name selected Material3 $selected; expected $expected. Update the pin and ABI checks together."
            }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyComposeMaterial3RuntimeAbi)
}

val verifyNetworkCoreArtifact = tasks.register("verifyNetworkCoreArtifact") {
    group = "verification"
    description = "Verify the exact published ARNE artifact and Android variant dependency graph."
    doLast {
        check(networkCoreVersion.matches(Regex("""0\.1\.0-exp-[a-f0-9]{12}"""))) {
            "Only the reviewed exact-head experimental NetworkCore version is allowed here"
        }
        check(networkCoreSha256.matches(Regex("[a-f0-9]{64}")))
        val file = configurations.detachedConfiguration(
            dependencies.create("dev.n2k02:networkcore:$networkCoreVersion@aar"),
        ).singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual == networkCoreSha256) { "NetworkCore AAR checksum mismatch" }
        listOf("debugCompileClasspath", "debugRuntimeClasspath",
            "releaseCompileClasspath", "releaseRuntimeClasspath").forEach { name ->
            val selected = configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }.filter {
                    it.group == "dev.n2k02" && it.name == "networkcore"
                }.map { it.version }.distinct()
            check(selected == listOf(networkCoreVersion)) {
                "$name selected unexpected NetworkCore versions: $selected"
            }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyNetworkCoreArtifact)
}
tasks.register("verifyArneConsumerRelease") {
    group = "verification"
    description = "Run signed minified exact-staged-AAR updater host on the connected emulator."
    if (providers.gradleProperty("arneSmoke").orNull != "true") {
        doLast { error("Enable the isolated smoke host and prepare a synthetic signed fixture first") }
    } else {
        dependsOn(verifyNetworkCoreArtifact, ":smoke:connectedReleaseAndroidTest")
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// AIDL-generated Java contains a compiler invocation with a random temporary
// dependency-file name. It is a build intermediate, not versioned source.
// Keep the actual source interface in the published sources JAR instead; the
// generated service class remains in the compiled AAR unchanged.
tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
    if (name == "sourceReleaseJar") {
        exclude("dev/n2k02/updater/ISelfUpdateService.java")
        from(layout.projectDirectory.dir("src/main/aidl")) {
            include("**/*.aidl")
        }
    }
}

// Original portable native metadata scanner, same fixed four ABIs as NetworkCore.
val buildMetadataJni = tasks.register<Exec>("buildMetadataJni") {
    group = "build setup"
    workingDir = rootProject.projectDir
    commandLine("bash", ".github/scripts/build-metadata.sh", generatedMetadataJni.get().asFile.absolutePath)
    inputs.dir(rootProject.file("native/metadata/src"))
    inputs.files(rootProject.file("native/metadata/Cargo.toml"),
        rootProject.file("native/metadata/Cargo.lock"), rootProject.file(".github/scripts/build-metadata.sh"))
    outputs.dir(generatedMetadataJni)
}
tasks.matching { it.name == "preBuild" || it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(buildMetadataJni)
}
providers.gradleProperty("updaterMetadataHostNativeDir").orNull?.let { dir ->
    tasks.withType<Test>().configureEach {
        systemProperty("java.library.path", project.file(dir).absolutePath)
        systemProperty("n2k02.updater.metadata.native.required", "true")
    }
}
