package dev.vis.hdr.data

import android.content.Context
import androidx.core.content.edit
import dev.vis.hdr.video.Look
import dev.vis.hdr.video.Preset
import dev.vis.hdr.video.Quality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class Accent(val label: String, val seed: Long) {
    WALLPAPER("Wallpaper", 0xFFFF7A2F),
    SUNSET("Sunset", 0xFFFF7A2F),
    GOLD("Gold", 0xFFE8A31B),
    PINK("Pink", 0xFFE8457E),
    VIOLET("Violet", 0xFF7B5CE0),
    BLUE("Blue", 0xFF3F7FD9),
    TEAL("Teal", 0xFF1E9C9C),
    GREEN("Green", 0xFF2E9E5B),
}

data class Settings(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val oled: Boolean = true,
    val accent: Accent = Accent.SUNSET,
    val preset: Preset = Preset.VIVID,
    /** The Custom look's sliders. */
    val exposure: Float = Preset.VIVID.exposure,
    val highlights: Float = Preset.VIVID.highlights,
    val vibrance: Float = Preset.VIVID.vibrance,
    val peakNits: Int = 1600,
    val quality: Quality = Quality.HIGH,
    val keepAudio: Boolean = true,
    /** Show the preview in real HDR on screens that can (brighter highlights than the rest of the UI). */
    val hdrPreview: Boolean = true,
    val autoUpdate: Boolean = true,
) {
    val look: Look
        get() = if (preset == Preset.CUSTOM) Look(exposure, highlights, vibrance, peakNits) else preset.look(peakNits)
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(migrate(load()))

    /** 1.1: the default peak went from 1000 to 1600 nits; move people who never changed it. */
    private fun migrate(s: Settings): Settings {
        if (sp.getInt("version", 1) >= 2) return s
        val out = if (s.peakNits == 1000) s.copy(peakNits = 1600) else s
        sp.edit { putInt("version", 2); putInt("peak", out.peakNits) }
        return out
    }
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private inline fun <reified E : Enum<E>> enumOf(key: String, default: E): E =
        sp.getString(key, null)?.let { v -> enumValues<E>().firstOrNull { it.name == v } } ?: default

    private fun load() = Settings().let { d ->
        Settings(
            theme = enumOf("theme", d.theme),
            oled = sp.getBoolean("oled", d.oled),
            accent = enumOf("accent", d.accent),
            preset = enumOf("preset", d.preset),
            exposure = sp.getFloat("exposure", d.exposure),
            highlights = sp.getFloat("highlights", d.highlights),
            vibrance = sp.getFloat("vibrance", d.vibrance),
            peakNits = sp.getInt("peak", d.peakNits).takeIf { it in dev.vis.hdr.video.PeakOptions } ?: d.peakNits,
            quality = enumOf("quality", d.quality),
            keepAudio = sp.getBoolean("audio", d.keepAudio),
            hdrPreview = sp.getBoolean("hdr_preview", d.hdrPreview),
            autoUpdate = sp.getBoolean("auto_update", d.autoUpdate),
        )
    }

    fun update(transform: (Settings) -> Settings) {
        val s = transform(_settings.value)
        _settings.value = s
        sp.edit {
            putString("theme", s.theme.name)
            putBoolean("oled", s.oled)
            putString("accent", s.accent.name)
            putString("preset", s.preset.name)
            putFloat("exposure", s.exposure)
            putFloat("highlights", s.highlights)
            putFloat("vibrance", s.vibrance)
            putInt("peak", s.peakNits)
            putString("quality", s.quality.name)
            putBoolean("audio", s.keepAudio)
            putBoolean("hdr_preview", s.hdrPreview)
            putBoolean("auto_update", s.autoUpdate)
        }
    }

    companion object {
        @Volatile private var instance: Prefs? = null
        fun get(context: Context): Prefs = instance ?: synchronized(this) {
            instance ?: Prefs(context.applicationContext).also { instance = it }
        }
    }
}
