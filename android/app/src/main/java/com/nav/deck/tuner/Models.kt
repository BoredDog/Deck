package com.nav.deck.tuner

/** A session announced by another app via ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION. */
data class SessionInfo(
    val sessionId: Int,
    val packageName: String,
    val appLabel: String,
    val contentType: Int,
    val openedAt: Long,
    val attached: Boolean,
    val hasControl: Boolean,
    val error: String?,
)

data class OutputDevice(val key: String, val name: String, val kind: Kind) {
    enum class Kind { SPEAKER, BLUETOOTH, WIRED, USB, OTHER }

    companion object {
        val SPEAKER = OutputDevice("speaker", "Phone speaker", Kind.SPEAKER)
    }
}

data class SelfTestResult(val time: Long, val passed: Boolean, val details: String)
