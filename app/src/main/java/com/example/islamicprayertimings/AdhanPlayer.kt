package com.example.islamicprayertimings

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.io.FileInputStream

/**
 * Plays the downloaded adhan. Owned by NextPrayService, which already runs as a foreground
 * service, so a second Service just for audio is unnecessary.
 *
 * [onError] is called (on the main thread) when the file can't be played, e.g. a corrupt download,
 * so the caller can delete it and fetch a fresh copy.
 */
class AdhanPlayer(
  private val context: Context,
  private val file: File,
  private val onError: () -> Unit
) {

  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private val attributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
    .build()

  private var player: MediaPlayer? = null
  private var focusRequest: AudioFocusRequest? = null

  /** Starts playback. Returns false if there is no file, or it couldn't be started. */
  fun play(): Boolean {
    stop()
    if (!file.exists()) return false

    val player = MediaPlayer().also { this.player = it }
    return try {
      FileInputStream(file).use { player.setDataSource(it.fd) } // MediaPlayer keeps its own copy of the fd
      player.setAudioAttributes(attributes)
      player.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK) // needs WAKE_LOCK permission
      player.setOnPreparedListener { it.start() }
      player.setOnCompletionListener { stop() }
      player.setOnErrorListener { _, _, _ ->
        stop()
        onError()
        true
      }
      requestFocus()
      player.prepareAsync()
      true
    } catch (_: Exception) {
      stop()
      onError()
      false
    }
  }

  fun stop() {
    player?.release()
    player = null
    abandonFocus()
  }

  private fun requestFocus() {
    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
      .setAudioAttributes(attributes)
      .build()
    focusRequest = request
    audioManager.requestAudioFocus(request) // pauses other media while the adhan plays
  }

  private fun abandonFocus() {
    focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    focusRequest = null
  }
}
