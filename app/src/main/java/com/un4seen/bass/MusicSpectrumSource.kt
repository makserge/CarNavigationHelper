package com.un4seen.bass

import com.smsoft.carnavigationhelper.viz.PcmSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The sound of the music player for the visualiser: the samples BASS is playing right now, read from the playback
 * buffer of the music stream with BASS_ChannelGetData. Reading does not take anything out of the buffer and does not
 * touch the output, so it adds no delay and no gaps to the music. The data is taken before the stream volume
 * (BASS_ATTRIB_VOL), so the bars keep their height while a voice prompt lowers the music; the normalisation gain and
 * the equaliser (DSP) are in it. The voice prompts are other streams and never show up here.
 *
 * [BassPlayer] publishes the handle of its stream in [handle]. [read] is called from one thread (the UI thread).
 */
object MusicSpectrumSource : PcmSource {
    /** The loaded music stream, 0 when there is none. A handle that was freed meanwhile only makes [read] return 0. */
    @Volatile
    var handle: Int = 0

    private val info = BASS.BASS_CHANNELINFO()
    private var infoHandle = 0
    private var channels = 2
    private var sampleRate = 44100
    private var bytes: ByteBuffer? = null
    private var floats: FloatBuffer? = null
    private var interleaved = FloatArray(0)

    override fun read(out: FloatArray, count: Int): Int {
        val h = handle
        if (h == 0) return 0
        return try {
            readFrom(h, out, count)
        } catch (_: UnsatisfiedLinkError) {
            // No BASS in this process (a test, a preview)
            0
        }
    }

    private fun readFrom(h: Int, out: FloatArray, count: Int): Int {
        if (BASS.BASS_ChannelIsActive(h) != BASS.BASS_ACTIVE_PLAYING) return 0
        if (h != infoHandle) {
            // A new song: its channel count and sample rate
            if (!BASS.BASS_ChannelGetInfo(h, info) || info.chans <= 0 || info.freq <= 0) return 0
            channels = info.chans
            sampleRate = info.freq
            infoHandle = h
        }
        val wanted = count * channels
        if (interleaved.size < wanted) {
            interleaved = FloatArray(wanted)
            val buffer = ByteBuffer.allocateDirect(wanted * 4).order(ByteOrder.nativeOrder())
            bytes = buffer
            floats = buffer.asFloatBuffer()
        }
        val buffer = bytes ?: return 0
        val view = floats ?: return 0
        val got = BASS.BASS_ChannelGetData(h, buffer, (wanted * 4) or BASS.BASS_DATA_FLOAT)
        if (got <= 0) return 0
        val frames = minOf(count, got / 4 / channels)
        view.position(0)
        view.get(interleaved, 0, frames * channels)
        // All channels in one, as the analyser of a browser mixes them down
        val scale = 1f / channels
        var p = 0
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += interleaved[p++]
            out[i] = sum * scale
        }
        for (i in frames until count) out[i] = 0f
        return sampleRate
    }
}
