package com.droiddeck.launcher.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager

/** The session screen's muted indicator: shown while game sound is off or the media volume is 0. */
object SoundIndicator {
    fun visible(gameSound: Boolean, volume: Int): Boolean = !gameSound || volume == 0

    /** The volume to set when the indicator is tapped: half of max when the stream is silent, otherwise unchanged. */
    fun volumeAfterTap(current: Int, max: Int): Int =
        if (current > 0 || max <= 0) current else (max / 2).coerceAtLeast(1)

    fun volume(context: Context): Int =
        audio(context).let { if (it.isStreamMute(AudioManager.STREAM_MUSIC)) 0 else it.getStreamVolume(AudioManager.STREAM_MUSIC) }

    fun enable(context: Context) {
        SessionPrefs.setGameSound(context, true)
        val audio = audio(context)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val target = volumeAfterTap(current, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        if (target != current) audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    /** Calls [onChange] on a media volume change or a game sound change; the returned function stops watching. */
    fun watch(context: Context, onChange: () -> Unit): () -> Unit {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = onChange()
        }
        // VOLUME_CHANGED_ACTION is a hidden SDK constant; the broadcast itself is stable and needs no permission.
        app.registerReceiver(receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply {
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
        }, Context.RECEIVER_NOT_EXPORTED)
        val stopSetting = SessionPrefs.watchGameSound(app, onChange)
        return { app.unregisterReceiver(receiver); stopSetting() }
    }

    private fun audio(context: Context) = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
}
