package dev.n2k02.updater.smoke

import android.os.Bundle
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import dev.n2k02.updater.*
import java.net.URL
import javax.net.ssl.HttpsURLConnection

private const val FIXTURE_REPOSITORY = "example/arne-smoke.invalid"
private const val FIXTURE_ORIGIN = "https://10.0.2.2"
private const val FIXTURE_METADATA = "$FIXTURE_ORIGIN/repos/$FIXTURE_REPOSITORY/releases/latest"
private const val PARSED_FIXTURE_ASSET = "https://github.com/$FIXTURE_REPOSITORY/releases/download/v2/update.apk"

/**
 * Non-shipped signed smoke host only. Use the controller's existing explicit source
 * injection and actual GitHub release parser; no override of production endpoint,
 * no legacy manifest fallback, no proxy/hostname-verification bypass. Only the
 * known synthetic asset's URL is mapped back to the isolated HTTPS fixture.
 */
private class FixtureReleaseSource(context: Context, private val autoFixture: Boolean = false) : GitHubReleaseSource() {
    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    override fun latest(config: UpdateConfig): UpdateRelease? {
        check(config.repository == FIXTURE_REPOSITORY && !config.experimentalEnabled && config.releaseTrack == null)
        // Test fixture only: avoid a transient emulator default-route transition
        // between the already verified Wi-Fi preflight and UI startup. Require
        // the same validated, unmetered active Wi-Fi; no process-wide binding.
        val network = checkNotNull(connectivity.activeNetwork)
        val caps = checkNotNull(connectivity.getNetworkCapabilities(network))
        check(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            connectivity.defaultProxy == null &&
            connectivity.getLinkProperties(network)?.httpProxy == null)
        val connection = network.openConnection(URL(FIXTURE_METADATA)) as HttpsURLConnection
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "N2K02Updater-Android")
        try {
            check(connection.responseCode == 200)
            val json = connection.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(65537)
                var offset = 0
                while (offset < buffer.size) {
                    val count = reader.read(buffer, offset, buffer.size - offset)
                    if (count == -1) break
                    offset += count
                }
                check(offset in 1..65536)
                String(buffer, 0, offset)
            }
            val parsed = GitHubReleaseSource.parseRelease(json, config.installedVersionCode,
                repository = config.repository) ?: return null
            check(parsed.apkUrl == PARSED_FIXTURE_ASSET)
            // Also exercise the real bounded feed scanner and unchanged
            // candidate selection on a second, synthetic-only release record.
            // It never becomes a download offer or changes the selected channel.
            val experiment = org.json.JSONObject(json).put("prerelease", true)
            val low = org.json.JSONObject(experiment.toString()).put("body", "Version code: 1")
            val ignored = org.json.JSONArray().put(org.json.JSONObject().put("not a release", "nested {} 😀"))
                .put("escaped, [] \" \\u0000")
            val tie = org.json.JSONObject(experiment.toString()).put("tag_name", "experimental-pr-1-run-99")
            val feed = " \r\n[$low, null, $ignored, -2.3e+9, $experiment, $tie] "
            val indexed = GitHubReleaseSource.parseExperimentalReleases(feed, config.installedVersionCode)
            check(indexed?.experimental == true && indexed.versionCode == parsed.versionCode &&
                indexed.tag == parsed.tag && indexed.apkUrl == parsed.apkUrl && indexed.sha256 == parsed.sha256)
            check(runCatching {
                GitHubReleaseSource.parseExperimentalReleases(feed.dropLast(2),
                    config.installedVersionCode)
            }.isFailure)
            Log.i("UpdaterArneSmoke", "Platform JSON cursor preserved mixed-feed order and rejected truncation")
            return parsed.copy(apkUrl = "$FIXTURE_ORIGIN/" + if (autoFixture) "auto-update.apk" else "update.apk")
        } catch (failure: Exception) {
            Log.e("UpdaterArneSmoke", "Synthetic metadata request failed type=${failure.javaClass.simpleName}")
            throw failure
        } finally { connection.disconnect() }
    }
}

class SmokeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = UpdateConfig(FIXTURE_REPOSITORY, packageName, 1L)
        val automaticFixture = intent.getBooleanExtra("auto_fixture", false)
        val activeFixture = intent.getBooleanExtra("active_fixture", true)
        val controller = UpdaterController(applicationContext, config,
            releaseSource = FixtureReleaseSource(applicationContext, automaticFixture),
            offerPreferences = getSharedPreferences("synthetic-update", MODE_PRIVATE))
        if (automaticFixture) controller.configureAutoInstall(object : UpdateAutoInstallGuard {
            override suspend fun isIdleForAutomaticUpdate() = !activeFixture
            override suspend fun tryAcquireInstallLease(): UpdateAutoInstallLease? =
                if (activeFixture) null else object : UpdateAutoInstallLease {
                    override suspend fun isStillIdle() = !activeFixture
                    override fun close() = Unit
                }
        })
        setContent {
            MaterialTheme {
                N2K02UpdatePage(controller, UpdateInstallGuard { false })
            }
        }
    }
}
