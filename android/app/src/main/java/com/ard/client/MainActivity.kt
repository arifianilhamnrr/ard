package com.ard.client

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.ard.client.ui.HomeScreen
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private var discovery: LanDiscoveryHelper? = null
    private var ardTick by mutableIntStateOf(0)
    private var nearby by mutableStateOf<List<NearbyServer>>(emptyList())
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ArdCore.nativeInit(filesDir.absolutePath)

        discovery = LanDiscoveryHelper(
            this,
            onArdHostsUpdated = { mainHandler.post { ardTick++ } },
            onNearby = { server ->
                mainHandler.post {
                    nearby = nearby.filterNot { it.protocol == server.protocol && it.name == server.name } + server
                }
            },
        )

        val metrics = resources.displayMetrics
        val maxRefresh = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Not every context has a display (e.g. some emulated environments).
            runCatching { display?.supportedModes?.maxOfOrNull { it.refreshRate }?.roundToInt() }.getOrNull() ?: 60
        } else {
            60
        }
        val screenSummary = "${metrics.widthPixels}×${metrics.heightPixels} · ${maxRefresh} Hz"
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()

        setContent {
            ArdLiquidTheme {
                HomeScreen(
                    versionLabel = "v$version",
                    screenSummary = screenSummary,
                    deviceName = deviceName,
                    mdnsTick = ardTick,
                    nearby = nearby,
                    onConnect = { profile ->
                        startActivity(
                            Intent(this, StreamActivity::class.java)
                                .putExtra(StreamActivity.EXTRA_PROFILE_JSON, profile.toJson()),
                        )
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        discovery?.start()
    }

    override fun onStop() {
        discovery?.stop()
        super.onStop()
    }
}
