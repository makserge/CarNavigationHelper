package com.un4seen.bass

import android.util.Log
import com.smsoft.carnavigationhelper.audio.MusicSound
import com.smsoft.carnavigationhelper.audio.MusicSoundProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Hooks the music sound chain (equaliser, preamp, balance, limiter: [MusicSoundProcessor]) into a BASS stream as a
 * floating-point DSP. Each stream gets its own processor, passed to the callback as its user object, so a stream that
 * is replaced never shares filter state with the next one. [update] applies new settings to the playing stream at
 * once (the processor glides to them, so nothing clicks).
 *
 * The DSP runs after BASS_ATTRIB_VOLDSP (normalisation and the player gain), so the limiter catches whatever they
 * add, and before BASS_ATTRIB_VOL (user volume and ducking), which only lowers.
 */
class BassSoundChain {
    companion object {
        // DSPs with a higher priority run first
        const val VOLDSP_PRIORITY = 100f
        const val DSP_PRIORITY = -100
        private const val TAG = "BassSoundChain"
    }

    private class Holder(val processor: MusicSoundProcessor) {
        var scratch = FloatArray(4096)
    }

    @Volatile
    private var settings = MusicSound()
    private var current: Holder? = null

    private val proc = BASS.DSPPROC { _, _, buffer, length, user ->
        val holder = user as? Holder ?: return@DSPPROC
        process(holder, buffer, length)
    }

    /** Puts the chain on the new stream [handle] (call once per stream, after it was created). */
    fun attach(handle: Int) {
        current = null
        if (handle == 0) return
        val info = BASS.BASS_CHANNELINFO()
        if (!BASS.BASS_ChannelGetInfo(handle, info) || info.freq <= 0 || info.chans <= 0) return
        val holder = Holder(MusicSoundProcessor(info.freq, info.chans).also { it.target = settings })
        BASS.BASS_ChannelSetAttribute(handle, BASS.BASS_ATTRIB_VOLDSP_PRIORITY, VOLDSP_PRIORITY)
        val dsp = BASS.BASS_ChannelSetDSPEx(handle, proc, holder, DSP_PRIORITY, BASS.BASS_DSP_FLOAT)
        if (dsp == 0) {
            Log.e(TAG, "Sound chain not attached: BASS error ${BASS.BASS_ErrorGetCode()}")
            return
        }
        current = holder
    }

    fun update(sound: MusicSound) {
        settings = sound
        current?.processor?.target = sound
    }

    // Runs on the BASS mixing thread: the float samples are copied out, processed and written back in place
    private fun process(holder: Holder, buffer: ByteBuffer?, length: Int) {
        if (buffer == null || length <= 0) return
        val channels = holder.processor.channels
        val count = length / 4
        val frames = count / channels
        if (frames <= 0) return
        val used = frames * channels
        if (holder.scratch.size < used) holder.scratch = FloatArray(used)
        val floats = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        floats.get(holder.scratch, 0, used)
        try {
            holder.processor.process(holder.scratch, frames)
        } catch (e: RuntimeException) {
            // The music goes on unprocessed rather than stopping
            return
        }
        floats.rewind()
        floats.put(holder.scratch, 0, used)
    }
}
