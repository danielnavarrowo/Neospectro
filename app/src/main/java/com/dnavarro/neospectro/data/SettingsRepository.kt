package com.dnavarro.neospectro.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import com.dnavarro.neospectro.Constants
import com.dnavarro.neospectro.ui.mainScreen.MainUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class SettingsRepository private constructor(context: Context) {

    private val appContext: Context = context.applicationContext

    companion object {
        @Volatile
        private var INSTANCE: SettingsRepository? = null

        fun getInstance(context: Context): SettingsRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SettingsRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(Constants.PRENS_NAME, Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(
        MainUiState(
            selectedTheme = prefs.getString(Constants.PREF_THEME, Constants.THEME_ICE) ?: Constants.THEME_ICE,
            reverseColors = prefs.getBoolean(Constants.PREF_REVERSE_COLORS, false),
            audioVizEnabled = prefs.getBoolean(Constants.PREF_AUDIO_VIZ, false),
            hasBgImage = prefs.getBoolean(Constants.PREF_HAS_BG_IMAGE, false),
            bgImageTrigger = 0,
            glowEnabled = prefs.getBoolean(Constants.PREF_GLOW_ENABLED, false),
            isCustomThemeEnabled = prefs.getBoolean(Constants.PREF_CUSTOM_THEME_ENABLED, false),
            customEdgeColor = prefs.getInt(Constants.PREF_CUSTOM_EDGE_COLOR, 0xFF0303FF.toInt()),
            customMiddleColor = prefs.getInt(Constants.PREF_CUSTOM_MIDDLE_COLOR, 0xFF7B7BFF.toInt()),
            customCenterColor = prefs.getInt(Constants.PREF_CUSTOM_CENTER_COLOR, 0xFFF1F1FF.toInt())
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _bgImageTrigger = MutableStateFlow(_uiState.value.bgImageTrigger)
    val bgImageTrigger: StateFlow<Int> = _bgImageTrigger.asStateFlow()

    fun getTheme(): String = _uiState.value.selectedTheme

    fun getActiveWaveTheme(): WaveTheme {
        (val selectedTheme1 = selectedTheme, val isCustomThemeEnabled1 = isCustomThemeEnabled, val customEdgeColor1 = customEdgeColor, val customMiddleColor1 = customMiddleColor, val customCenterColor1 = customCenterColor) = _uiState.value
        return if (isCustomThemeEnabled1) {
            WaveTheme(
                id = Constants.THEME_CUSTOM,
                edgeColor = customEdgeColor1,
                middleColor = customMiddleColor1,
                centerColor = customCenterColor1
            )
        } else {
            ThemeRepository.getTheme(selectedTheme1)
        }
    }

    fun isReverseColors(): Boolean = _uiState.value.reverseColors

    fun isAudioVizEnabled(): Boolean = _uiState.value.audioVizEnabled

    fun hasBgImage(): Boolean = _uiState.value.hasBgImage

    fun isGlowEnabled(): Boolean = _uiState.value.glowEnabled

    fun getBackgroundImageFile(): File {
        return File(appContext.filesDir, "bg_image.jpg")
    }

    fun updateCustomThemeEnabled(enabled: Boolean) {
        _uiState.update { it.copy(isCustomThemeEnabled = enabled) }
        prefs.edit { putBoolean(Constants.PREF_CUSTOM_THEME_ENABLED, enabled) }
    }

    fun updateCustomColors(edge: Int, middle: Int, center: Int) {
        _uiState.update {
            it.copy(
                customEdgeColor = edge,
                customMiddleColor = middle,
                customCenterColor = center
            )
        }
        prefs.edit {
            putInt(Constants.PREF_CUSTOM_EDGE_COLOR, edge)
            putInt(Constants.PREF_CUSTOM_MIDDLE_COLOR, middle)
            putInt(Constants.PREF_CUSTOM_CENTER_COLOR, center)
        }
    }

    fun updateTheme(theme: String) {
        _uiState.update { it.copy(selectedTheme = theme) }
        prefs.edit { putString(Constants.PREF_THEME, theme) }
    }

    fun updateReverseColors(reverse: Boolean) {
        _uiState.update { it.copy(reverseColors = reverse) }
        prefs.edit { putBoolean(Constants.PREF_REVERSE_COLORS, reverse) }
    }

    fun updateAudioVizEnabled(enabled: Boolean) {
        _uiState.update { it.copy(audioVizEnabled = enabled) }
        prefs.edit { putBoolean(Constants.PREF_AUDIO_VIZ, enabled) }
    }

    fun updateHasBgImage(hasImage: Boolean) {
        _uiState.update { it.copy(hasBgImage = hasImage) }
        prefs.edit { putBoolean(Constants.PREF_HAS_BG_IMAGE, hasImage) }
    }

    fun updateGlowEnabled(enabled: Boolean) {
        _uiState.update { it.copy(glowEnabled = enabled) }
        prefs.edit { putBoolean(Constants.PREF_GLOW_ENABLED, enabled) }
    }

    suspend fun saveBackgroundImage(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val file = getBackgroundImageFile()
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(file).use { output ->
                    input.copyTo(output)
                }
            } ?: return@withContext false

            prefs.edit { putBoolean(Constants.PREF_HAS_BG_IMAGE, true) }
            _bgImageTrigger.update { it + 1 }
            _uiState.update {
                it.copy(
                    hasBgImage = true,
                    bgImageTrigger = it.bgImageTrigger + 1
                )
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
