package com.smsoft.carnavigationhelper.vehicle.export

import android.content.Context
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The build date of the app, for the clock guard of the export. It comes from the versionCode (yyyyMMddNN, bumped with every build), which is baked
 * into the APK: unlike lastUpdateTime or the APK file time it does not depend on the device clock at install. BuildConfig is off.
 */
object BuildDate {
    /** UTC midnight of the build day, or 0 (no guard) when the version code is not a date. */
    fun epochMs(context: Context): Long = runCatching {
        @Suppress("DEPRECATION")
        val code = context.packageManager.getPackageInfo(context.packageName, 0).let {
            if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
        }
        fromVersionCode(code)
    }.getOrDefault(0L)

    fun fromVersionCode(code: Long): Long = runCatching {
        val d = code / 100
        LocalDate.of((d / 10_000).toInt(), ((d / 100) % 100).toInt(), (d % 100).toInt()).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
    }.getOrDefault(0L)
}
