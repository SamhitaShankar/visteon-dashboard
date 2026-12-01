package org.maplibre.navigation.android.navigation.ui.v5.voice;

import android.media.AudioManager;

class SpeechAudioFocusDelegate implements AudioFocusDelegate {

  private final AudioManager audioManager;
  private boolean hasAudioFocus = false;

  SpeechAudioFocusDelegate(AudioManager audioManager) {
    this.audioManager = audioManager;
  }

  @Override
  public synchronized void requestFocus() {
    if (audioManager != null && !hasAudioFocus) {
      int result = audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
      hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
    }
  }

  @Override
  public synchronized void abandonFocus() {
    if (audioManager != null && hasAudioFocus) {
      audioManager.abandonAudioFocus(null);
      hasAudioFocus = false;
    }
  }
}
