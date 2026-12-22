package com.nav.deck

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelUuid
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.nio.ByteBuffer
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * "Lock when my phone leaves" on the Mac (docs/sync.md "Phone nearby"): while the Mac's snapshot says `near`, the phone
 * advertises over Bluetooth a code that changes every 10 minutes. Only the Mac, which holds the link key, can match it.
 */
object Near {
    const val SERVICE = "5C2DE9E4-7BFE-4174-BAE9-D6004BFB13B8"
    const val WINDOW = 600_000L

    private fun hmac(key: ByteArray, msg: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(msg)

    /** `nk` = HMAC-SHA256(K, "deck/near/v1"). */
    fun key(k: ByteArray) = hmac(k, "deck/near/v1".toByteArray())

    fun window(now: Long) = Math.floorDiv(now, WINDOW)

    /** First 8 bytes of HMAC-SHA256(nk, "deck/near/" || window as 8 bytes big-endian). */
    fun token(k: ByteArray, window: Long): ByteArray =
        hmac(key(k), "deck/near/".toByteArray() + ByteBuffer.allocate(8).putLong(window).array()).copyOf(8)

    /** The code on the air now (hex), null when not advertising. */
    @Volatile var sending: String? = null
        private set
    private var callback: AdvertiseCallback? = null

    fun allowed(c: Context) = c.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

    private fun adapter(c: Context) = c.getSystemService(BluetoothManager::class.java)?.adapter

    fun bluetoothOn(c: Context) = adapter(c)?.isEnabled == true

    /** Starts, stops or changes the code to match the Mac's setting, the permission, Bluetooth and the time window. */
    @SuppressLint("MissingPermission") // checked in allowed()
    @Synchronized fun sync(c: Context) {
        val link = LinkSync.link(c)
        val adv = if (link != null && LinkSync.snapshot(c)?.near == true && allowed(c)) adapter(c)?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser else null
        if (link == null || adv == null) return stop(c)
        val code = token(link.key, window(System.currentTimeMillis()))
        val hex = code.joinToString("") { "%02x".format(it) }
        if (hex == sending) return
        stop(c)
        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) { synchronized(Near) { if (callback === this) { callback = null; sending = null } } }
        }
        // Not connectable and no name: 26 bytes, inside a legacy advertisement. The Mac only reads the service data.
        val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(false).setTimeout(0).build()
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addServiceData(ParcelUuid(UUID.fromString(SERVICE)), code).build()
        if (runCatching { adv.startAdvertising(settings, data, cb) }.isSuccess) { callback = cb; sending = hex }
    }

    @SuppressLint("MissingPermission")
    @Synchronized fun stop(c: Context) {
        callback?.let { cb -> runCatching { adapter(c)?.bluetoothLeAdvertiser?.stopAdvertising(cb) } }
        callback = null
        sending = null
    }
}

/** Shown while the Mac's "Lock when my phone leaves" is on: says what it does before Android asks for nearby devices. */
@Composable
fun NearSection(resumes: Int) {
    val ctx = LocalContext.current
    var allowed by remember { mutableStateOf(Near.allowed(ctx)) }
    var tried by remember { mutableStateOf(false) }
    var checks by remember { mutableIntStateOf(0) }
    LaunchedEffect(resumes, allowed) { allowed = Near.allowed(ctx); Near.sync(ctx); checks++ }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it; tried = true }
    val state = remember(checks, LinkSync.version) {
        when {
            !allowed -> "Not allowed"
            !Near.bluetoothOn(ctx) -> "Bluetooth is off"
            Near.sending != null -> "On"
            else -> "Off"
        }
    }
    Section("Lock your Mac", "Your Mac locks when this phone is away. Deck sends a short Bluetooth code that changes every 10 minutes; only your Mac can match it.") {
        ListRow("Nearby code", value = state, valueColor = if (state == "On") C.live else C.warn)
        if (!allowed) ActionRow("Allow nearby devices") {
            if (tried) ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
            else ask.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
    }
}
