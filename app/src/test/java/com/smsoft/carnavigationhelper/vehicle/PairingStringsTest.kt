package com.smsoft.carnavigationhelper.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The texts of the pairing step screen: complete in English and German, short, and the 27 old keys are gone
class PairingStringsTest {
    private fun res(dir: String): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val f = File(d, "app/src/main/res/$dir")
            if (f.isDirectory) return f
            val g = File(d, "src/main/res/$dir")
            if (g.isDirectory) return g
            d = d.parentFile
        }
        error("res/$dir not found")
    }

    private fun load(dir: String): Map<String, String> {
        val map = HashMap<String, String>()
        val re = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        res(dir).listFiles { f -> f.name.endsWith(".xml") }!!.forEach { f ->
            re.findAll(f.readText()).forEach { map[it.groupValues[1]] = it.groupValues[2].replace("&amp;", "&") }
        }
        return map
    }

    private val en = load("values")
    private val de = load("values-de")

    private val newKeys = (
        "step_replug step_choose step_confirm t_permission h_permission t_bt_off h_bt_off t_replug h_replug t_none h_none t_search_failed " +
            "h_search_failed t_other h_other h_blocked t_old h_old h_old_settings bt_settings t_found h_found t_choose h_choose h_found_replace " +
            "go cancel t_confirm h_confirm t_done h_done done_button h_refused t_not_confirmed h_not_confirmed t_no_answer h_no_answer t_update " +
            "h_update try_again search_again back ring_time ring_cd_time ring_cd_search ring_cd_confirm bt_on step_cd"
        ).split(" ").map { "vehicle_pair_$it" }

    private val removed = (
        "vehicle_pair_hint vehicle_pair_scanning vehicle_pair_none_found vehicle_pair_pairing vehicle_pair_busy vehicle_pair_done " +
            "vehicle_pair_done_close vehicle_pair_scan_again vehicle_pair_row_paired vehicle_pair_row_pairing vehicle_pair_row_stale " +
            "vehicle_pair_row_ready vehicle_pair_row_replace vehicle_pair_row_other vehicle_pair_row_blocked vehicle_pair_row_update_unknown " +
            "vehicle_pair_row_old_bond vehicle_pair_closed_help vehicle_old_bond_hint vehicle_problem_permission vehicle_problem_bt_off " +
            "vehicle_problem_scan_failed vehicle_problem_bond_failed vehicle_problem_no_answer vehicle_problem_refused vehicle_stale_bond_text " +
            "vehicle_open_bluetooth_settings"
        ).split(" ")

    @Test
    fun theCountsMatchTheSpec() {
        assertEquals(48, newKeys.size)
        assertEquals(27, removed.size)
    }

    @Test
    fun everyNewKeyExistsInBothLanguages() {
        val kept = listOf(
            "vehicle_pair_title", "vehicle_pair_remove_old", "vehicle_pair_replace_title", "vehicle_pair_replace_text", "vehicle_pair_replace_confirm",
            "vehicle_allow_bluetooth", "vehicle_forget_adapter_holds", "vehicle_issue_no_answer",
        )
        (newKeys + kept).forEach {
            assertTrue("en $it", !en[it].isNullOrBlank())
            assertTrue("de $it", !de[it].isNullOrBlank())
        }
    }

    @Test
    fun theObsoleteKeysAreGone() {
        removed.forEach {
            assertFalse("en $it", en.containsKey(it))
            assertFalse("de $it", de.containsKey(it))
        }
    }

    @Test
    fun formatArgumentsMatchBetweenLanguages() {
        val re = Regex("%\\d\\$[0-9]*[sd]")
        newKeys.forEach {
            val a = re.findAll(en[it]!!).map { m -> m.value }.sorted().toList()
            val b = re.findAll(de[it]!!).map { m -> m.value }.sorted().toList()
            assertEquals(it, a, b)
        }
    }

    @Test
    fun titlesAreShortAndHelpIsOneShortSentence() {
        for (map in listOf(en, de)) {
            newKeys.filter { it.startsWith("vehicle_pair_t_") }.forEach {
                assertTrue("$it: ${map[it]}", words(map[it]!!) <= 6)
            }
            newKeys.filter { it.startsWith("vehicle_pair_h_") }.forEach {
                val t = map[it]!!
                // 10 words: "Swipe down the top bar and tap PAIR & CONNECT." (the "&" counts as a word)
                assertTrue("$it: $t", words(t) <= 10)
                assertEquals("one sentence: $t", 1, t.count { c -> c == '.' })
            }
        }
    }

    // Limits per width (review 2026-12-10, 3.2): usable width 312 dp at font scale 1.3, 9.8 / 9.4 / 11.4 dp per character for
    // label / body / headline. A cheap guard, not a layout proof (the layout tests below do the measured part).
    private val buttonKeys = listOf(
        "vehicle_allow_bluetooth", "vehicle_pair_bt_on", "vehicle_pair_bt_settings", "vehicle_pair_remove_old", "vehicle_pair_go",
        "vehicle_pair_replace_confirm", "vehicle_pair_cancel", "vehicle_pair_done_button", "vehicle_pair_try_again",
        "vehicle_pair_search_again", "vehicle_pair_back",
    )

    // The longest piece between spaces or hyphens: it cannot be broken any further
    private fun longestPart(s: String) = s.split(Regex("[\\s-]+")).maxOf { it.length }

    @Test
    fun buttonLabelsFitOneLineOfAFullWidthButton() {
        for ((lang, map) in listOf("en" to en, "de" to de)) buttonKeys.forEach {
            assertTrue("$lang $it: ${map[it]}", map[it]!!.length <= 18)
        }
    }

    @Test
    fun stepLabelsAreShort() {
        for ((lang, map) in listOf("en" to en, "de" to de)) listOf("step_replug", "step_choose", "step_confirm").map { "vehicle_pair_$it" }.forEach {
            val t = map[it]!!
            assertTrue("$lang $it: $t", t.length <= 12 && words(t) <= 2)
        }
    }

    @Test
    fun titlesFitTwoLinesOfTheNarrowScreen() {
        val keys = newKeys.filter { it.startsWith("vehicle_pair_t_") } + "vehicle_pair_replace_title"
        for ((lang, map) in listOf("en" to en, "de" to de)) keys.forEach {
            val t = map[it]!!
            assertTrue("$lang $it: $t", t.length <= 32 && longestPart(t) <= 20)
        }
    }

    @Test
    fun helpTextFitsThreeLinesOfTheNarrowScreen() {
        val keys = newKeys.filter { it.startsWith("vehicle_pair_h_") }
        for ((lang, map) in listOf("en" to en, "de" to de)) keys.forEach {
            val t = map[it]!!.replace("%1\$s", "x".repeat(12))
            assertTrue("$lang $it: $t", t.length <= 48 && longestPart(t) <= 24)
        }
    }

    @Test
    fun theStepDescriptionKeepsItsThreeArguments() {
        for (map in listOf(en, de)) {
            val t = map["vehicle_pair_step_cd"]!!
            assertTrue(t, "%1\$d" in t && "%2\$d" in t && "%3\$s" in t)
        }
    }

    @Test
    fun theConfirmScreenTellsWhatToTap() {
        assertEquals("Confirm the pairing", en["vehicle_pair_t_confirm"])
        assertEquals("Swipe down the top bar and tap PAIR & CONNECT.", en["vehicle_pair_h_confirm"])
        assertTrue(de["vehicle_pair_h_confirm"]!!.contains("&"))
        for (map in listOf(en, de)) assertTrue("%1\$d" in map["vehicle_pair_ring_cd_confirm"]!!)
    }

    private fun words(s: String) = s.trim().split(Regex("\\s+")).size
}
