package com.nav.deck.tuner

import kotlinx.coroutines.flow.MutableStateFlow

/** Live, process-wide state published by [TunerService] for the UI. */
object TunerState {
    val serviceRunning = MutableStateFlow(false)
    val sessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    val outputDevice = MutableStateFlow(OutputDevice.SPEAKER)

    /** Media/game players currently registered with AudioManager (any app). */
    val mediaPlayers = MutableStateFlow(0)

    /** Since when media players have existed while zero sessions were attached (null = not now). */
    val unprocessedSince = MutableStateFlow<Long?>(null)

    val broadcastsReceived = MutableStateFlow(0)
    val lastBroadcastAt = MutableStateFlow<Long?>(null)
    val selfTest = MutableStateFlow<SelfTestResult?>(null)
}

