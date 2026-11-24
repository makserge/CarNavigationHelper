// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.viz

/** A source of the newest played audio, as mono floats in -1..1. UI thread only, must not allocate or block. */
interface PcmSource {
    /**
     * Writes [count] mono samples (newest last) into [out] and returns the sample rate in Hz, or 0 when nothing
     * plays; in that case [out] is left as it was. Missing samples are zero filled.
     */
    fun read(out: FloatArray, count: Int): Int
}
