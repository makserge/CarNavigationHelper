package com.smsoft.carnavigationhelper.vehicle

// Human-readable form of a 3-byte UDS fault code (ISO 14229 DTC format): the first two bytes are an SAE J2012 code
// (system letter + 4 hex digits), the third byte is the failure type (FTB) from the public J2012-DA / ISO 14229 list.
// The component meaning of a code is manufacturer-specific and not public: [known] holds the few that are confirmed
// and is where more are added; every other code shows the decoded code and its failure type only.
data class DtcDescription(val sae: String, val failureType: String?, val known: String?)

object DtcDescriber {
    // key "<ecu>:<hex code>" -> text (en, de); only codes whose meaning is confirmed
    private val known = mapOf<String, Pair<String, String>>()

    private val ftb: Map<Int, Pair<String, String>> = listOf(
        "01|General electrical failure|Allgemeiner elektrischer Fehler",
        "02|General signal failure|Allgemeiner Signalfehler",
        "04|System internal failure|Interner Systemfehler",
        "08|Bus signal / message failure|Bussignal- / Nachrichtenfehler",
        "09|Component failure|Bauteilfehler",
        "11|Circuit short to ground|Kurzschluss nach Masse",
        "12|Circuit short to battery|Kurzschluss nach Plus",
        "13|Circuit open|Leitungsunterbrechung",
        "14|Circuit short to ground or open|Kurzschluss nach Masse oder Unterbrechung",
        "15|Circuit short to battery or open|Kurzschluss nach Plus oder Unterbrechung",
        "16|Circuit voltage below threshold|Spannung unter Schwelle",
        "17|Circuit voltage above threshold|Spannung über Schwelle",
        "18|Circuit current below threshold|Strom unter Schwelle",
        "19|Circuit current above threshold|Strom über Schwelle",
        "1A|Circuit resistance below threshold|Widerstand unter Schwelle",
        "1B|Circuit resistance above threshold|Widerstand über Schwelle",
        "1C|Circuit voltage out of range|Spannung außerhalb des Bereichs",
        "1F|Circuit intermittent|Wackelkontakt",
        "21|Signal amplitude below minimum|Signalamplitude unter Minimum",
        "22|Signal amplitude above maximum|Signalamplitude über Maximum",
        "23|Signal stuck low|Signal hängt auf Low",
        "24|Signal stuck high|Signal hängt auf High",
        "25|Signal shape / waveform failure|Signalform fehlerhaft",
        "26|Signal rate of change below threshold|Signaländerung zu langsam",
        "27|Signal rate of change above threshold|Signaländerung zu schnell",
        "28|Signal bias level out of range|Signal-Offset außerhalb des Bereichs",
        "29|Signal not usable|Signal unbrauchbar",
        "2F|Signal erratic|Signal unstetig",
        "31|No signal|Kein Signal",
        "32|Unusable serial data received|Unbrauchbare serielle Daten empfangen",
        "33|Alive / sequence counter incorrect|Alive-/Sequenzzähler fehlerhaft",
        "34|Signal protection calculation incorrect|Signalabsicherung fehlerhaft",
        "35|Signal below allowable range|Signal unter zulässigem Bereich",
        "36|Signal above allowable range|Signal über zulässigem Bereich",
        "41|General checksum failure|Allgemeiner Prüfsummenfehler",
        "42|General memory failure|Allgemeiner Speicherfehler",
        "44|Data memory failure|Datenspeicherfehler",
        "45|Program memory failure|Programmspeicherfehler",
        "46|Calibration / parameter memory failure|Kalibrier-/Parameterspeicherfehler",
        "47|Watchdog / safety processor failure|Watchdog-/Sicherheitsprozessor-Fehler",
        "49|Internal electronic failure|Interner Elektronikfehler",
        "4A|Incorrect component installed|Falsches Bauteil verbaut",
        "4B|Over temperature|Übertemperatur",
        "51|Not programmed|Nicht programmiert",
        "52|Not activated|Nicht aktiviert",
        "53|Deactivated|Deaktiviert",
        "54|Missing calibration|Kalibrierung fehlt",
        "55|Not configured|Nicht konfiguriert",
        "61|Signal calculation erroneous|Signalberechnung fehlerhaft",
        "62|Signal compare failure|Signalvergleich fehlgeschlagen",
        "63|Circuit / component protection time-out|Schutz-Timeout",
        "64|Signal plausibility failure|Signal nicht plausibel",
        "65|Signal has too few transitions|Zu wenige Signalwechsel",
        "66|Signal has too many transitions|Zu viele Signalwechsel",
        "67|Signal incorrect after event|Signal nach Ereignis fehlerhaft",
        "71|Actuator stuck|Aktor hängt",
        "72|Actuator stuck open|Aktor hängt offen",
        "73|Actuator stuck closed|Aktor hängt geschlossen",
        "77|Commanded position not reachable|Sollposition nicht erreichbar",
        "7A|Fluid leak or seal failure|Flüssigkeitsleck / Dichtungsfehler",
        "7B|Low fluid level|Flüssigkeitsstand niedrig",
    ).associate { line ->
        val (k, en, de) = line.split("|")
        k.toInt(16) to (en to de)
    }

    fun describe(ecu: Int, code: String, german: Boolean): DtcDescription {
        val v = code.toIntOrNull(16) ?: return DtcDescription(code, null, null)
        val hi = v shr 8
        val letter = "PCBU"[(hi shr 14) and 3]
        val sae = "%c%X%03X".format(letter, (hi shr 12) and 3, hi and 0xFFF)
        val pick = { p: Pair<String, String> -> if (german) p.second else p.first }
        return DtcDescription(
            sae = "$sae-%02X".format(v and 0xFF),
            failureType = ftb[v and 0xFF]?.let(pick),
            known = known["$ecu:${code.uppercase()}"]?.let(pick),
        )
    }
}
