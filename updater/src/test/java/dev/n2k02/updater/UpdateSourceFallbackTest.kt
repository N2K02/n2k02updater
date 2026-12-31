package dev.n2k02.updater

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class UpdateSourceFallbackTest {
    private val stable = UpdateRelease("v2.0", 20L, emptyList(),
        "https://github.com/N2K02/SEQ/releases/download/v2.0/app.apk", 100L,
        "a".repeat(64), false)

    @Test fun githubIsAuthoritativeEvenWhenLegacyManifestExists() {
        var manifestCalls = 0
        val actual = UpdateSourceFallback.resolve(
            published = { manifestCalls++; stable.copy(versionCode = 19L) },
            github = { stable },
        )
        assertEquals(stable, actual)
        assertEquals(0, manifestCalls)
    }

    @Test fun noGithubExperimentalDoesNotFallBackToStaleManifest() {
        var manifestCalls = 0
        val actual = UpdateSourceFallback.resolve(
            published = { manifestCalls++; stable },
            github = { null },
        )
        assertNull(actual)
        assertEquals(0, manifestCalls)
    }

    @Test fun githubFailureIsNotHiddenByLegacyManifest() {
        try {
            UpdateSourceFallback.resolve(
                published = { stable },
                github = { throw IOException("GitHub unavailable") },
            )
            fail("Expected GitHub network failure")
        } catch (_: IOException) {
            // Retry remains the controller's responsibility.
        }
    }

    @Test fun explicitGithubSourceStillWinsOverLegacyManifest() {
        var githubCalls = 0
        var legacyCalls = 0
        val source = object : GitHubReleaseSource() {
            override fun latest(config: UpdateConfig): UpdateRelease? {
                githubCalls++
                return parseRelease("""{"tag_name":"v2.0","body":"Version code: 20","draft":false,
                    "prerelease":false,"assets":[{"name":"app.apk",
                    "browser_download_url":"https://github.com/example/smoke/releases/download/v2.0/app.apk",
                    "size":100,"digest":"sha256:${"a".repeat(64)}"}]}""",
                    config.installedVersionCode, repository = config.repository)
            }
        }
        val config = UpdateConfig("example/smoke", "dev.example.smoke", 1L)
        val selected = UpdateSourceFallback.resolve(
            published = { legacyCalls++; stable },
            github = { source.latest(config) },
        )
        assertEquals(1, githubCalls)
        assertEquals(0, legacyCalls)
        assertEquals(20L, selected?.versionCode)
        assertEquals("https://github.com/example/smoke/releases/download/v2.0/app.apk", selected?.apkUrl)
    }

    @Test fun noPublishedSourceUsesGithub() {
        assertEquals(stable, UpdateSourceFallback.resolve(null, { stable }))
    }
}
