package dev.n2k02.updater

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class NetworkCoreProfileContractTest {
    private fun source(path: String) = listOf(File(path), File("../$path")).first { it.isFile }.readText()

    @Test fun publishedDefaultRemainsFullAndSlimIsExplicitHostOptIn() {
        val build = source("updater/build.gradle.kts")
        assertTrue(build.contains("implementation(\"dev.n2k02:networkcore:\$networkCoreVersion\")"))
        assertFalse(build.contains("networkcore-updater"))
        val smoke = source("smoke/build.gradle.kts")
        assertTrue(smoke.contains("orElse(\"full\")"))
        assertTrue(smoke.contains("dependencySubstitution"))
        assertTrue(smoke.contains("setOf(\"networkcore\", \"networkcore-updater\")"))
        assertTrue(smoke.contains("listOf(expectedCoreModule to exactCoreVersion)"))
        assertTrue(smoke.contains("networkCoreSlimSha256"))
        assertTrue(smoke.contains("edges.isNotEmpty()"))
        val properties = source("gradle.properties")
        assertTrue(properties.contains("networkCoreSlimSha256=298842d3409e41eabb88a9b21e39bf59fed641d81588f48f4f8a75f93d39d8ed"))
    }

    @Test fun bothProfilesRunOnBothPageSizesBeforePublication() {
        val workflow = source(".github/workflows/arne-experimental.yml")
        for (profile in listOf("full", "slim")) {
            assertEquals(2, Regex("core_profile: " + profile).findAll(workflow).count())
        }
        assertTrue(workflow.contains("needs: [build, consumer]"))
        val smoke = source(".github/scripts/verify-arne-consumer.sh")
        assertTrue(smoke.contains("ArnePassiveNative_sampleNative"))
        assertTrue(smoke.contains("ARNE_UPDATER_NATIVE_OK"))
        assertTrue(smoke.contains("FIXTURE_RANGE_OK"))
    }
}
