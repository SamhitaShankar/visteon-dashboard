package org.maplibre.navigation.android.example.visteon.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.FragmentVisteonMusicBinding
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.DeveloperDiagnosticsCategory
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsActivity
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.media.MediaAppLabelResolver
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaManager
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences
import java.util.Locale

class VisteonMusicFragment : Fragment() {

    private var _binding: FragmentVisteonMusicBinding? = null
    private val binding get() = _binding!!

    private var isTrackingSeekBar = false
    private var isTrackingVolumeBar = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVisteonMusicBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnMusicGrantAccess.setOnClickListener {
            startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
        }
        binding.btnMusicDevOrSettings.setOnClickListener {
            if (VisteonAppPreferences.settings.value.developerModeEnabled) {
                startActivity(
                    Intent(requireContext(), VisteonBleDiagnosticsActivity::class.java)
                        .putExtra(VisteonBleDiagnosticsActivity.EXTRA_CATEGORY, DeveloperDiagnosticsCategory.MUSIC.name)
                )
            } else {
                startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
            }
        }

        binding.btnMusicPrev.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_PREV)
        }
        binding.btnMusicNext.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_NEXT)
        }
        binding.btnMusicPlayPause.setOnClickListener {
            val st = VisteonCommCoordinator.uiState.value.mediaState.playbackState
            val cmd = if (st == MediaPlaybackState.PLAYING || st == MediaPlaybackState.BUFFERING) {
                BleCommandName.MEDIA_PAUSE
            } else {
                BleCommandName.MEDIA_PLAY
            }
            VisteonCommCoordinator.runLoopbackCommand(cmd)
        }

        binding.seekBarMusicPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = VisteonCommCoordinator.uiState.value.mediaState.durationMs ?: 0L
                if (dur > 0L) {
                    binding.tvMusicElapsed.text = formatTime((dur * progress) / 1000L)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingSeekBar = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingSeekBar = false
                val dur = VisteonCommCoordinator.uiState.value.mediaState.durationMs ?: return
                if (dur <= 0L || seekBar == null) return
                val targetMs = (dur * seekBar.progress) / 1000L
                VisteonCommCoordinator.runLoopbackCommand(
                    BleCommandName.MEDIA_SEEK,
                    mapOf("pos_ms" to targetMs.toString())
                )
            }
        })

        binding.seekBarMusicVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val maxVol = VisteonCommCoordinator.uiState.value.mediaState.maxVolume
                binding.tvMusicVolumeValue.text = "$progress/$maxVol"
                VisteonCommCoordinator.runLoopbackCommand(
                    BleCommandName.MEDIA_SET_VOLUME,
                    mapOf("vol" to progress.toString())
                )
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingVolumeBar = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingVolumeBar = false
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonMediaManager.activeArtworkPreview.collect { bmp ->
                        if (bmp != null && !bmp.isRecycled) {
                            binding.ivMusicArtwork.setImageBitmap(bmp)
                            binding.ivMusicArtwork.imageTintList = null
                            binding.ivMusicArtwork.setPadding(0, 0, 0, 0)
                        } else {
                            val pad = (48 * resources.displayMetrics.density).toInt()
                            binding.ivMusicArtwork.setPadding(pad, pad, pad, pad)
                            binding.ivMusicArtwork.setImageResource(R.drawable.ic_visteon_music)
                            binding.ivMusicArtwork.imageTintList = ColorStateList.valueOf(
                                ContextCompat.getColor(requireContext(), R.color.visteon_text_muted)
                            )
                        }
                    }
                }
                launch {
                    VisteonCommCoordinator.uiState
                        .map { it.mediaState }
                        .distinctUntilChanged()
                        .collectLatest { ms ->
                            renderMediaState(ms)
                            renderProgressOnly(ms)
                            if (ms.isSessionActive && ms.playbackState == MediaPlaybackState.PLAYING) {
                                while (isActive) {
                                    delay(1000L)
                                    renderProgressOnly(VisteonCommCoordinator.uiState.value.mediaState)
                                }
                            }
                        }
                }
            }
        }
    }

    private fun renderMediaState(ms: VisteonMediaState) {
        binding.cardMusicPermissionRequired.visibility =
            if (ms.hasNotificationAccess) View.GONE else View.VISIBLE

        if (!ms.hasNotificationAccess) {
            binding.tvMusicTitle.text = "Notification access required"
            binding.tvMusicArtistAlbum.text = "Grant notification access to inspect active media"
            binding.tvMusicAppSource.text = "Access Needed"
        } else if (!ms.isSessionActive) {
            binding.tvMusicTitle.text = "No music playing"
            binding.tvMusicArtistAlbum.text = "Play music to get started"
            binding.tvMusicAppSource.text = "No Active Session"
        } else {
            binding.tvMusicTitle.text = ms.title?.takeIf { it.isNotBlank() } ?: "Playing Audio"
            val artistAlbum = listOfNotNull(
                ms.artist?.takeIf { it.isNotBlank() },
                ms.album?.takeIf { it.isNotBlank() }
            ).joinToString(" • ")
            binding.tvMusicArtistAlbum.text = artistAlbum.ifBlank { "Unknown Artist" }
            val friendlyApp = MediaAppLabelResolver.safeUiAppName(ms.appName, ms.sourcePackage)
            binding.tvMusicAppSource.text = "$friendlyApp • ${formatPlaybackStateLabel(ms.playbackState)}"
        }

        val isPlaying = ms.playbackState == MediaPlaybackState.PLAYING || ms.playbackState == MediaPlaybackState.BUFFERING
        binding.btnMusicPlayPause.setImageResource(
            if (isPlaying) R.drawable.ic_visteon_pause else R.drawable.ic_visteon_play
        )
        binding.btnMusicPlayPause.isEnabled = ms.isSessionActive &&
            (if (isPlaying) ms.supportedActions.canPause else ms.supportedActions.canPlay)
        binding.btnMusicPrev.isEnabled = ms.isSessionActive && ms.supportedActions.canPrevious
        binding.btnMusicNext.isEnabled = ms.isSessionActive && ms.supportedActions.canNext

        if (!isTrackingVolumeBar) {
            binding.seekBarMusicVolume.max = ms.maxVolume.coerceAtLeast(1)
            binding.seekBarMusicVolume.progress = ms.currentVolume.coerceIn(0, ms.maxVolume.coerceAtLeast(1))
            binding.tvMusicVolumeValue.text = "${ms.currentVolume}/${ms.maxVolume}"
        }
    }

    private fun renderProgressOnly(ms: VisteonMediaState) {
        if (isTrackingSeekBar) return
        val dur = if (ms.isSessionActive) (ms.durationMs ?: 0L).coerceAtLeast(0L) else 0L
        val pos = ms.computeCurrentPositionMs(SystemClock.elapsedRealtime())
        binding.seekBarMusicPlayer.isEnabled = ms.isSessionActive && ms.supportedActions.canSeek && dur > 0L
        binding.seekBarMusicPlayer.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        binding.tvMusicElapsed.text = formatTime(pos)
        binding.tvMusicDuration.text = formatTime(dur)
    }

    override fun onResume() {
        super.onResume()
        VisteonMediaManager.refreshActiveSessions()
    }

    private fun formatPlaybackStateLabel(state: MediaPlaybackState): String {
        return when (state) {
            MediaPlaybackState.PLAYING -> "Playing"
            MediaPlaybackState.PAUSED -> "Paused"
            MediaPlaybackState.BUFFERING -> "Buffering"
            MediaPlaybackState.STOPPED -> "Stopped"
            MediaPlaybackState.ERROR -> "Error"
            MediaPlaybackState.UNAVAILABLE -> "Idle"
        }
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms.coerceAtLeast(0L)) / 1000L
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
