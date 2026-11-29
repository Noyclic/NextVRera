package com.noyclic.questphonexr.sandbox

import android.content.Context

/** Render-only hand material presets. They never alter tracking or OpenXR joint data. */
internal enum class HandMeshPalette(
    val label: String,
    val colorArgb: Int,
    val red: Float,
    val green: Float,
    val blue: Float
) {
    CYAN("Бирюзовый", 0xFF36D7F2.toInt(), 0.212f, 0.843f, 0.949f),
    VIOLET("Фиолетовый", 0xFF9B7CFF.toInt(), 0.608f, 0.486f, 1.000f),
    EMERALD("Изумрудный", 0xFF36E0A1.toInt(), 0.212f, 0.878f, 0.631f),
    ORANGE("Оранжевый", 0xFFFFAA45.toInt(), 1.000f, 0.667f, 0.271f),
    ROSE("Розовый", 0xFFFF6F91.toInt(), 1.000f, 0.435f, 0.569f),
    ICE("Ледяной", 0xFFEAF6FF.toInt(), 0.918f, 0.965f, 1.000f),
    GOLD("Золотой", 0xFFFFD166.toInt(), 1.000f, 0.820f, 0.400f),
    MAGENTA("Маджента", 0xFFEA67FF.toInt(), 0.918f, 0.404f, 1.000f),
    LIME("Лаймовый", 0xFFB9F36B.toInt(), 0.725f, 0.953f, 0.420f);

    companion object {
        fun fromStoredName(value: String?): HandMeshPalette =
            entries.firstOrNull { it.name == value } ?: CYAN
    }
}

/** Stores only the user's visual preference; it has no connection to tracking settings. */
internal class HandMeshPaletteStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    fun load(): HandMeshPalette =
        HandMeshPalette.fromStoredName(preferences.getString(KEY_PALETTE, null))

    fun save(palette: HandMeshPalette) {
        preferences.edit().putString(KEY_PALETTE, palette.name).apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "sandbox_hand_appearance"
        const val KEY_PALETTE = "fill_palette"
    }
}
