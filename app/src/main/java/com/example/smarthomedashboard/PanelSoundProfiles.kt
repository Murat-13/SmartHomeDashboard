package com.example.smarthomedashboard

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject

/** Per-source settings for the tablet speaker. Old tile fields provide defaults for existing installations. */
internal object PanelSoundProfiles {
    data class Rule(
        val signal: Boolean = true,
        val voice: Boolean = true,
        val quiet: Boolean = true,
        val maxVolume: Int = 100,
        val melody: String = ""
    ) {
        fun volume(settings: VoiceAlertSettings, minute: Int): Float {
            if (settings.isQuiet(minute) && !quiet) return 0f
            return settings.volumeAt(minute, maxVolume)
        }
    }

    data class Source(val key: String, val legacy: Rule)

    fun ring(tileId: String, config: DoorbellConfig) = Source("ring:$tileId", Rule(
        voice = config.ringVoice, quiet = config.quietPercent > 0, maxVolume = config.ringVolume, melody = config.ringTone))

    fun offline(tileId: String, config: DoorbellConfig) = Source("offline:$tileId", Rule(
        signal = config.offlineSound, voice = config.offlineSound))

    fun recording(tileId: String, config: RecordingConfig) = Source("recording:$tileId", Rule(
        signal = config.voiceProblems, voice = config.voiceProblems))

    fun energy(config: EnergyConfig, event: EnergyEvent): Source {
        val rule = config.alerts.rule(event)
        return Source("energy:${config.systemId}:${event.key}", Rule(
            signal = rule.enabled && rule.sound, voice = rule.enabled && rule.voice, quiet = rule.night))
    }

    fun get(context: Context, source: Source): Rule {
        val raw = prefs(context).getString(source.key, null) ?: return source.legacy
        return try {
            val json = JSONObject(raw)
            Rule(json.getBoolean("signal"), json.getBoolean("voice"), json.getBoolean("quiet"),
                json.optInt("volume", 100).coerceIn(0, 100), json.optString("melody"))
        } catch (_: org.json.JSONException) { source.legacy }
    }

    fun migrate(context: Context, tiles: List<com.example.smarthomedashboard.data.TileEntity>) {
        val prefs = prefs(context)
        val newSources = linkedMapOf<String, Rule>()
        fun add(source: Source) {
            if (!prefs.contains(source.key)) newSources.putIfAbsent(source.key, source.legacy)
        }
        for (tile in tiles.sortedByDescending { it.enabled }) {
            if (DoorbellConfig.isVideo(tile.type)) {
                add(recording(tile.id, RecordingConfig.from(tile.config)))
                if (tile.type == DoorbellConfig.TYPE) {
                    val config = DoorbellConfig.from(tile.config)
                    add(ring(tile.id, config))
                    add(offline(tile.id, config))
                }
            } else if (tile.type == EnergyConfig.TYPE) {
                val config = EnergyConfig.from(tile.config)
                EnergyEvent.entries.forEach { add(energy(config, it)) }
            }
        }
        if (newSources.isNotEmpty()) prefs.edit { newSources.forEach { (key, rule) -> putString(key, encode(rule)) } }
    }

    fun save(context: Context, source: Source, rule: Rule) {
        prefs(context).edit { putString(source.key, encode(rule)) }
        PanelAlerts.soundSettingsChanged()
    }

    private fun encode(rule: Rule) = JSONObject().put("signal", rule.signal).put("voice", rule.voice).put("quiet", rule.quiet)
        .put("volume", rule.maxVolume).put("melody", rule.melody).toString()

    private fun prefs(context: Context) = context.getSharedPreferences("panel_sound_profiles", Context.MODE_PRIVATE)
}
