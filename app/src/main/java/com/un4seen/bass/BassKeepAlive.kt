package com.un4seen.bass

import android.util.Log
import com.smsoft.carnavigationhelper.audio.KeepAliveSignal
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One permanent stream of the app's BASS output that plays [KeepAliveSignal] (very low TPDF dither): the output device,
 * and with it the whole audio path behind it, never goes idle while it plays. It is not music: nothing in the app counts
 * it as music, the music ducking does not touch it (its own handle, volume 1), and at -72 dBFS it is inaudible.
 * Mixed into the same output as the music and the prompts, so the car still sees one player. Call from the main thread.
 */
class BassKeepAlive(private val signal: KeepAliveSignal = KeepAliveSignal()) {
    private var handle = 0
    private var acquired = false
    // BASS keeps calling this from its own thread: the reference must stay reachable
    private var proc: BASS.STREAMPROC? = null
    private var scratch = FloatArray(0)

    val isRunning: Boolean get() = handle != 0

    /** True when it plays now (false: BASS refused). Already running: true. */
    fun start(): Boolean {
        if (handle != 0) return true
        if (!acquired) acquired = BassOutput.acquire()
        if (!acquired) return false
        val p = BASS.STREAMPROC { _, buffer, length, _ -> fill(buffer, length) }
        val h = BASS.BASS_StreamCreate(RATE, CHANNELS, BASS.BASS_SAMPLE_FLOAT, p, null)
        if (h == 0) {
            Log.e(TAG, "Keep-alive stream not created: BASS error ${BASS.BASS_ErrorGetCode()}")
            stopOutput()
            return false
        }
        BASS.BASS_ChannelSetAttribute(h, BASS.BASS_ATTRIB_VOL, 1f)
        if (!BASS.BASS_ChannelPlay(h, false)) {
            Log.e(TAG, "Keep-alive stream not started: BASS error ${BASS.BASS_ErrorGetCode()}")
            BASS.BASS_StreamFree(h)
            stopOutput()
            return false
        }
        proc = p
        handle = h
        return true
    }

    fun stop() {
        val h = handle
        handle = 0
        if (h != 0) BASS.BASS_StreamFree(h)
        proc = null
        stopOutput()
    }

    private fun stopOutput() {
        if (acquired) BassOutput.release()
        acquired = false
    }

    /** The play position in bytes (0 when not running, -1 when BASS cannot tell). */
    fun positionBytes(): Long {
        val h = handle
        return if (h == 0) 0L else BASS.BASS_ChannelGetPosition(h, BASS.BASS_POS_BYTE)
    }

    // On a BASS thread
    private fun fill(buffer: ByteBuffer, length: Int): Int {
        val floats = length / 4
        if (scratch.size < floats) scratch = FloatArray(floats)
        signal.fill(scratch, 0, floats)
        buffer.order(ByteOrder.nativeOrder())
        buffer.position(0)
        buffer.asFloatBuffer().put(scratch, 0, floats)
        return floats * 4
    }

    companion object {
        private const val TAG = "BassKeepAlive"
        const val RATE = 44100
        const val CHANNELS = 2

        /** Bytes of the stream per ms (float samples, interleaved): for the readiness check of the position. */
        const val BYTES_PER_MS = RATE * CHANNELS * 4 / 1000.0
    }
}
