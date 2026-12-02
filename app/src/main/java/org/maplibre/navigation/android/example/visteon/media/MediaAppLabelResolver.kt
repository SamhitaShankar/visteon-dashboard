package org.maplibre.navigation.android.example.visteon.media

import java.util.Locale

/**
 * Resolves friendly user-facing media player names from Android PackageManager labels
 * or known media application mappings, preventing raw package identifiers from appearing
 * in normal user-facing UI while preserving raw packages internally.
 */
object MediaAppLabelResolver {

    const val FALLBACK_LABEL = "Media player"

    private val KNOWN_MEDIA_APP_LABELS: Map<String, String> = mapOf(
        "com.spotify.music" to "Spotify",
        "com.spotify.lite" to "Spotify Lite",
        "com.google.android.apps.youtube.music" to "YouTube Music",
        "com.google.android.youtube" to "YouTube",
        "org.videolan.vlc" to "VLC",
        "com.apple.android.music" to "Apple Music",
        "com.amazon.mp3" to "Amazon Music",
        "com.aspiro.tidal" to "TIDAL",
        "deezer.android.app" to "Deezer",
        "com.soundcloud.android" to "SoundCloud",
        "com.pandora.android" to "Pandora",
        "com.maxmpz.audioplayer" to "Poweramp",
        "in.krosbits.musicolet" to "Musicolet",
        "com.gaana" to "Gaana",
        "com.jio.media.jiobeats" to "JioSaavn",
        "com.bsbportal.music" to "Wynk Music",
        "com.sec.android.app.music" to "Samsung Music",
        "com.miui.player" to "Music",
        "com.oppo.music" to "Music",
        "com.oneplus.music" to "Music",
        "com.audible.application" to "Audible",
        "com.pocketcasts.android" to "Pocket Casts",
        "com.bambuna.podcastaddict" to "Podcast Addict",
        "com.bandcamp.android" to "Bandcamp",
        "org.foobar2000.foobar2000" to "foobar2000",
        "com.plexapp.android" to "Plexamp",
        "com.aimp.player" to "AIMP"
    )

    fun looksLikePackageName(value: String?): Boolean {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.contains(' ')) return false
        val dotIdx = trimmed.indexOf('.')
        if (dotIdx <= 0 || dotIdx >= trimmed.length - 1) return false
        return trimmed.all { it.isLetterOrDigit() || it == '.' || it == '_' }
    }

    /**
     * Resolves a human-readable application name. Prefers a valid PackageManager display label,
     * falls back to known media app mappings when Android 11+ package visibility blocks queries,
     * and returns [FALLBACK_LABEL] if unavailable.
     */
    fun resolveDisplayName(packageName: String?, pmLabel: String? = null): String {
        val cleanLabel = pmLabel?.trim()
        if (!cleanLabel.isNullOrEmpty() &&
            !cleanLabel.equals(packageName, ignoreCase = true) &&
            !looksLikePackageName(cleanLabel)
        ) {
            return cleanLabel
        }

        val normalizedPkg = packageName?.trim()?.lowercase(Locale.US)
        if (!normalizedPkg.isNullOrEmpty()) {
            KNOWN_MEDIA_APP_LABELS[normalizedPkg]?.let { return it }
        }

        return FALLBACK_LABEL
    }

    /**
     * Ensures normal UI surfaces never display raw package identifiers even if a legacy state
     * snapshot provided one.
     */
    fun safeUiAppName(appName: String?, sourcePackage: String?): String {
        return resolveDisplayName(packageName = sourcePackage, pmLabel = appName)
    }
}
