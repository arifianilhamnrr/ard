package com.ard.client.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ard.client.ArdCore
import com.ard.client.GeistMonoFontFamily
import com.ard.client.LocalLiquidGlass
import com.ard.client.moonlight.NvHttp
import com.ard.client.moonlight.NvIdentity
import com.ard.client.moonlight.NvPairing
import com.ard.client.moonlight.SunshineHost
import com.ard.client.moonlight.SunshineStore
import kotlin.concurrent.thread

data class PairDraft(val hostName: String = "", val address: String = "", val port: Int = 48100)

/** ARD Host pairing: type the PIN shown by the host's tray or terminal. */
@Composable
fun ArdPairDialog(
    initial: PairDraft,
    deviceName: String,
    onDismiss: () -> Unit,
    onPaired: (String) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    var address by remember { mutableStateOf(initial.address) }
    var portText by remember { mutableStateOf(initial.port.toString()) }
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val handler = remember { Handler(Looper.getMainLooper()) }

    Modal(
        title = if (initial.hostName.isNotEmpty()) "Pair with ${initial.hostName}" else "Pair an ARD Host",
        subtitle = "Enter the 4-digit PIN from the ARD Host menu or terminal.",
        onDismiss = onDismiss,
        maxWidth = 460,
        footer = {
            ArdButton("Cancel", onDismiss, enabled = !busy)
            ArdButton(
                "Pair",
                {
                    busy = true
                    error = null
                    val port = portText.toIntOrNull() ?: 48100
                    thread(name = "ard-pair") {
                        val (ok, message) = ArdCore.pairHost(address.trim(), port, pin.trim(), deviceName)
                        handler.post {
                            busy = false
                            if (ok) onPaired(message) else error = message
                        }
                    }
                },
                kind = ButtonKind.PRIMARY,
                enabled = address.isNotBlank() && pin.isNotBlank(),
                busy = busy,
            )
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field("Host address", address, { address = it }, Modifier.weight(2f), mono = true)
            Field("Port", portText, { portText = it.filter(Char::isDigit) }, Modifier.weight(1f), keyboard = KeyboardType.Number, mono = true)
        }
        Field(
            "PIN",
            pin,
            { if (it.length <= 6) pin = it.filter(Char::isDigit) },
            Modifier.fillMaxWidth(),
            keyboard = KeyboardType.Number,
            mono = true,
        )
        error?.let { Text(it, color = glass.statusDanger, style = MaterialTheme.typography.bodySmall) }
    }
}

private sealed interface PairState {
    data object Working : PairState
    data class Failed(val message: String) : PairState
}

/**
 * Sunshine pairing is the reverse of ARD's: the tablet shows the PIN and the user types it into
 * Sunshine's web page. Starts as soon as the dialog opens.
 */
@Composable
fun SunshinePairDialog(
    address: String,
    port: Int,
    deviceName: String,
    onDismiss: () -> Unit,
    onPaired: (SunshineHost) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var pin by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<PairState>(PairState.Working) }

    DisposableEffect(attempt) {
        pin = NvPairing.newPin()
        state = PairState.Working
        val session = SunshinePairing(context.applicationContext, address, port, deviceName, pin)
        session.start(
            onSuccess = onPaired,
            onFailure = { state = PairState.Failed(it) },
        )
        onDispose { session.cancel() }
    }

    Modal(
        title = "Pair with Sunshine",
        subtitle = address,
        onDismiss = onDismiss,
        maxWidth = 460,
        footer = {
            ArdButton("Cancel", onDismiss)
            if (state is PairState.Failed) ArdButton("Try again", { attempt++ }, kind = ButtonKind.PRIMARY)
        },
    ) {
        when (val current = state) {
            is PairState.Working -> {
                Text(
                    "On the computer, open https://localhost:47990 (Sunshine's web page), go to PIN, " +
                        "and enter this number:",
                    color = glass.textSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        pin,
                        color = glass.textPrimary,
                        fontFamily = GeistMonoFontFamily,
                        fontSize = 48.sp,
                        letterSpacing = 12.sp,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = glass.accent, strokeWidth = 2.dp)
                    Text("Waiting for the PIN…", color = glass.textMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
            is PairState.Failed -> Text(current.message, color = glass.statusDanger, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** The blocking pairing exchange on its own thread, cancellable while it waits for the PIN. */
private class SunshinePairing(
    private val context: Context,
    private val address: String,
    private val port: Int,
    private val deviceName: String,
    private val pin: String,
) {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    @Volatile private var http: NvHttp? = null

    fun start(onSuccess: (SunshineHost) -> Unit, onFailure: (String) -> Unit) {
        thread(name = "ard-sunshine-pair") {
            try {
                val identity = NvIdentity.loadOrCreate(context.filesDir)
                val client = NvHttp(address, port, identity).also { http = it }
                val info = client.serverInfo()
                if (cancelled) return@thread
                val certificate = NvPairing(client, identity).pair(pin, info, deviceName)
                val host = SunshineHost(info.uniqueId, info.hostName, address, port, info.httpsPort, certificate.encoded)
                SunshineStore(context.filesDir).save(host)
                handler.post { if (!cancelled) onSuccess(host) }
            } catch (e: Exception) {
                val message = when (e) {
                    is java.net.ConnectException, is java.net.NoRouteToHostException, is java.net.UnknownHostException ->
                        "Cannot reach Sunshine at $address:$port. Is it running, and is the address right?"
                    is java.net.SocketTimeoutException -> "Sunshine did not answer in time."
                    else -> e.message ?: "Pairing failed"
                }
                handler.post { if (!cancelled) onFailure(message) }
            }
        }
    }

    fun cancel() {
        cancelled = true
        http?.abort()
    }
}
