package com.smsoft.carnavigationhelper.vehicle.mock

import android.content.res.AssetManager

// Loads assets/scenarios/*.csv. A file that does not parse is skipped (the unit tests parse every shipped file, so a
// broken asset shows up there, not as a crash on the phone)
class AssetScenarioSource(private val assets: AssetManager, private val dir: String = "scenarios") : ScenarioSource {
    override fun load(): List<Scenario> {
        val names = assets.list(dir)?.filter { it.endsWith(".csv") }?.sorted().orEmpty()
        return names.mapNotNull { name ->
            runCatching {
                ScenarioCsv.parse(assets.open("$dir/$name").bufferedReader(Charsets.UTF_8).use { it.readText() })
            }.getOrNull()
        }.sortedBy { it.id }
    }
}
