package com.un4seen.bass

import android.util.Log

/**
 * The one BASS output of the process, used by the music player. Each user acquires it once
 * and releases it once; BASS is freed only when the last user is gone, so a prompt never loses its output because the
 * music player was released (or the other way round). Both play into the same output: the car sees one player.
 */
object BassOutput {
    private const val TAG = "BassOutput"
    private var users = 0
    private var initialised = false

    /** BASS_CONFIG_SRC for every stream: 4 = 64-point sinc, the best BASS offers. */
    private const val SRC_QUALITY = 4

    /** The device's output sample rate (AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE), set by the player before [acquire]; 0 = unknown. */
    @Volatile
    var nativeRate = 0

    /**
     * DIAGNOSTICS ONLY, compile-time switch, always false in a release: BASS_CONFIG_DEV_NONSTOP at BASS_Init makes the
     * device run for the whole process lifetime without a playing channel. It is deliberately NOT tied to any setting:
     * BASS is initialised once (the music player keeps it initialised), so the setting could not switch it off again, the
     * output would never stop between trips (the car keeps the box as its source, `isMusicActive` stays true) and the
     * a cold start could not be reproduced. The keep-alive stream does the job with an explicit
     * lifetime (trip + grace). Result of the BASS_SetConfig call: see [nonStopApplied].
     */
    private const val DIAGNOSTIC_NON_STOP = false

    /** True/false: what BASS answered to the last BASS_SetConfig(DEV_NONSTOP); null: not tried yet. */
    @Volatile
    var nonStopApplied: Boolean? = null
        private set

    /** True when the output is (now) usable. Every acquire that returned true needs one [release]. */
    @Synchronized
    fun acquire(): Boolean {
        if (!initialised) {
            nonStopApplied = BASS.BASS_SetConfig(BASS.BASS_CONFIG_DEV_NONSTOP, if (DIAGNOSTIC_NON_STOP) 1 else 0)
            // 2026-12-09g: the music runs in 32-bit float end to end. FLOATDSP also covers a stream that could not be
            // made float (its DSP then still works on floats); the sample-rate conversion is the best one BASS has
            val floatDsp = BASS.BASS_SetConfig(BASS.BASS_CONFIG_FLOATDSP, 1)
            val srcWanted = BASS.BASS_SetConfig(BASS.BASS_CONFIG_SRC, SRC_QUALITY)
            // The output rate is the device's own (BASS ignores the BASS_Init rate on Android without BASS_DEVICE_FREQ,
            // which is never used: forcing a rate would add a resampling when the device runs at another one)
            val rateAsked = if (nativeRate > 0) nativeRate else 48000
            if (BASS.BASS_Init(-1, rateAsked, 0) || BASS.BASS_ErrorGetCode() == BASS.BASS_ERROR_ALREADY) {
                initialised = true
                logInit(rateAsked, floatDsp, srcWanted)
            } else {
                Log.e(TAG, "BASS Init Error: ${BASS.BASS_ErrorGetCode()}")
                return false
            }
        }
        users++
        return true
    }

    // One line after a successful init: what BASS accepted and what the device really runs at
    private fun logInit(rateAsked: Int, floatDsp: Boolean, srcWanted: Boolean) {
        val info = BASS.BASS_INFO()
        val got = BASS.BASS_GetInfo(info)
        Log.i(
            TAG,
            "init rate asked=$rateAsked device property=$nativeRate BASS_INFO.freq=${if (got) info.freq else -1} " +
                "initflags=${if (got) info.initflags else -1} latency=${if (got) info.latency else -1} minbuf=${if (got) info.minbuf else -1} " +
                "version=0x${Integer.toHexString(BASS.BASS_GetVersion())} FLOATDSP accepted=$floatDsp " +
                "SRC asked=${SRC_QUALITY} accepted=$srcWanted SRC now=${BASS.BASS_GetConfig(BASS.BASS_CONFIG_SRC)} " +
                "CONFIG_FLOAT=${BASS.BASS_GetConfig(BASS.BASS_CONFIG_FLOAT)} DEV_BUFFER=${BASS.BASS_GetConfig(BASS.BASS_CONFIG_DEV_BUFFER)}",
        )
        if (!srcWanted) Log.w(TAG, "BASS_CONFIG_SRC=$SRC_QUALITY not accepted (error ${BASS.BASS_ErrorGetCode()}): the default stays")
    }

    @Synchronized
    fun release() {
        if (users <= 0) return
        users--
        if (users == 0 && initialised) {
            BASS.BASS_Free()
            initialised = false
        }
    }
}
