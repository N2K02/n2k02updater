package dev.n2k02.updater.smoke

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import dev.n2k02.updater.*

class SmokeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = UpdateConfig("example/arne-smoke.invalid", packageName, 1L)
        val controller = UpdaterController(applicationContext, config,
            publishedSource = PublishedUpdateSource("https://10.0.2.2:18443"),
            offerPreferences = getSharedPreferences("synthetic-update", MODE_PRIVATE))
        setContent {
            MaterialTheme {
                N2K02UpdatePage(controller, UpdateInstallGuard { false })
            }
        }
    }
}
