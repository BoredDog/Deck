package com.nav.deck

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper

/** Find my phone: answers the Mac's `locate` with where the phone is (docs/sync.md). Nothing leaves it but that reply. */
object Find {
    private val main = Handler(Looper.getMainLooper())

    fun fine(c: Context) = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun background(c: Context) = c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // checked in locate()
    fun locate(c: Context) {
        val lm = c.getSystemService(LocationManager::class.java)
        if (!fine(c)) return reply(c, Relay.noLocation("Location isn't allowed for Deck on the phone. Open Deck › More › Your Mac › Find my phone."))
        if (!background(c)) return reply(c, Relay.noLocation("Deck can't read the location in the background. On the phone, allow location \"all the time\" for Deck."))
        val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
            ?: return reply(c, Relay.noLocation("Location is switched off on the phone."))
        val stop = CancellationSignal()
        main.postDelayed({ stop.cancel() }, 30_000) // getCurrentLocation has no timeout of its own
        lm.getCurrentLocation(provider, stop, c.mainExecutor) { fix ->
            main.removeCallbacksAndMessages(null)
            if (fix != null) return@getCurrentLocation send(c, fix, false)
            val old = lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
            if (old != null) send(c, old, true) else reply(c, Relay.noLocation("The phone couldn't find where it is."))
        }
    }

    private fun send(c: Context, l: Location, lastKnown: Boolean) = reply(c, Relay.location(l.latitude, l.longitude, l.accuracy, l.time, lastKnown))

    private fun reply(c: Context, f: Array<Pair<String, Any>>) = LinkSync.post(c, "location", *f, slot = "location")
}
