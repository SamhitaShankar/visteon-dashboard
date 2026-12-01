package org.maplibre.navigation.android.navigation.ui.v5.voice;

import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import androidx.annotation.RequiresApi;

@RequiresApi(api = Build.VERSION_CODES.O)
class Api26AudioFocusDelegate implements AudioFocusDelegate {

  private static final int FOCUS_GAIN = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;

  private final AudioManager audioManager;
  private final AudioFocusRequest audioFocusRequest;
  private boolean hasAudioFocus = false;

  Api26AudioFocusDelegate(AudioManager audioManager) {
    this.audioManager = audioManager;
    AudioAttributes attributes = new AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
      .build();
    audioFocusRequest = new AudioFocusRequest.Builder(FOCUS_GAIN)
      .setAudioAttributes(attributes)
      .build();
  }

  @Override
  public synchronized void requestFocus() {
    if (audioManager != null && !hasAudioFocus) {
      int result = audioManager.requestAudioFocus(audioFocusRequest);
      hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
    }
  }

  @Override
  public synchronized void abandonFocus() {
    if (audioManager != null && hasAudioFocus) {
      audioManager.abandonAudioFocusRequest(audioFocusRequest);
      hasAudioFocus = false;
    }
  }
}
