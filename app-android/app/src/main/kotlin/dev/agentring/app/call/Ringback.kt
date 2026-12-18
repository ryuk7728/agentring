package dev.agentring.app.call

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * The "ring… ring…" you hear while calling the agent, until it answers (the daemon may let the
 * call ring for a few seconds first: `AGENTRING_ANSWER_DELAY`). Without it the phone is silent
 * while ringing, which feels broken rather than like a call.
 *
 * Double-ring cadence (as in India / the UK): 400 Hz + 450 Hz, 0.4 s on, 0.2 s off, 0.4 s on,
 * 2.0 s off, looped. Generated once into a static [AudioTrack] on the voice-call signalling
 * stream, so it comes out of the earpiece / speaker / headset like the call itself.
 */
class Ringback {
    private var track: AudioTrack? = null

    @Synchronized
    fun start() {
        if (track != null) return
        try {
            val pcm = cadence()
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            t.write(pcm, 0, pcm.size)
            t.setLoopPoints(0, pcm.size, -1)
            t.play()
            track = t
            Log.i(TAG, "ringback on")
        } catch (e: Exception) {
            Log.w(TAG, "cannot play ringback", e) // never let the tone break the call
        }
    }

    @Synchronized
    fun stop() {
        val t = track ?: return
        track = null
        runCatching { t.pause(); t.flush() }
        runCatching { t.release() }
        Log.i(TAG, "ringback off")
    }

    private fun cadence(): ShortArray {
        val on = (0.4 * RATE).toInt()
        val gap = (0.2 * RATE).toInt()
        val rest = (2.0 * RATE).toInt()
        val out = ShortArray(on + gap + on + rest)
        fun burst(from: Int) {
            val fade = RATE / 100 // 10 ms ramps, no clicks
            for (i in 0 until on) {
                val s = i.toDouble() / RATE
                val env = min(1.0, min(i, on - 1 - i).toDouble() / fade)
                val v = (sin(2 * PI * 400 * s) + sin(2 * PI * 450 * s)) / 2 * env * AMPLITUDE
                out[from + i] = (v * Short.MAX_VALUE).toInt().toShort()
            }
        }
        burst(0)
        burst(on + gap)
        return out
    }

    private companion object {
        const val TAG = "agentring.ringback"
        const val RATE = 16_000
        const val AMPLITUDE = 0.35
    }
}
