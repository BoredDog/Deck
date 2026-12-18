package com.nav.deck.tuner

import org.json.JSONArray
import org.json.JSONObject

/** JSON (de)serialisation for the values stored in SharedPreferences. Tolerates missing/corrupt fields. */
object SettingsCodec {
    fun encodePresets(presets: List<Preset>): String = JSONArray().apply {
        presets.forEach { p ->
            put(JSONObject().put("id", p.id).put("name", p.name).put("preamp", p.preampDb.toDouble()).put("bands", bands(p.bandsDb)))
        }
    }.toString()

    fun decodePresets(json: String?): List<Preset> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                runCatching {
                    val o = arr.getJSONObject(i)
                    Preset(o.getString("id"), o.getString("name"), bands(o.getJSONArray("bands")), o.optDouble("preamp", 0.0).toFloat(), builtIn = false)
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    fun encodeProfiles(profiles: Map<String, DeviceProfile>): String = JSONObject().apply {
        profiles.forEach { (key, p) ->
            put(
                key,
                JSONObject()
                    .put("name", p.deviceName)
                    .put("preset", p.presetId ?: JSONObject.NULL)
                    .put("bands", bands(p.bandsDb))
                    .put("preamp", p.preampDb.toDouble())
                    .put("boost", p.boostDb.toDouble()),
            )
        }
    }.toString()

    fun decodeProfiles(json: String?): Map<String, DeviceProfile> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            obj.keys().asSequence().mapNotNull { key ->
                runCatching {
                    val o = obj.getJSONObject(key)
                    key to DeviceProfile(
                        deviceKey = key,
                        deviceName = o.optString("name", key),
                        presetId = if (o.isNull("preset")) null else o.getString("preset"),
                        bandsDb = bands(o.getJSONArray("bands")),
                        preampDb = EqBands.clampPreamp(o.optDouble("preamp", 0.0).toFloat()),
                        boostDb = EqBands.clampBoost(o.optDouble("boost", 0.0).toFloat()),
                    )
                }.getOrNull()
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun bands(values: List<Float>) = JSONArray().apply { values.forEach { put(it.toDouble()) } }

    private fun bands(arr: JSONArray): List<Float> {
        require(arr.length() == EqBands.COUNT)
        return List(EqBands.COUNT) { EqBands.clampBand(arr.getDouble(it).toFloat()) }
    }
}
