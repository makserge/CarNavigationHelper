package com.smsoft.carnavigationhelper.nav.events

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class FixtureAutobahnClientTest {
    private class Fallback : AutobahnClient {
        val asked = mutableListOf<String>()
        override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? {
            asked += "$road-${type.path}"
            return null
        }
    }

    @Test
    fun aFixtureFileAnswersOtherwiseTheFallbackIsAsked() = runBlocking {
        val dir = Files.createTempDirectory("fixture").toFile()
        try {
            java.io.File(dir, "A93-roadworks.json").writeText(
                """{"roadworks":[{"identifier":"x","title":"A93 | Test","coordinate":{"lat":49.1,"long":12.0}}]}"""
            )
            val fallback = Fallback()
            val client = FixtureAutobahnClient(dir, fallback)
            assertEquals(listOf("x"), client.fetch("A93", RoadEventType.ROADWORKS)?.map { it.identifier })
            assertNull(client.fetch("A93", RoadEventType.CLOSURE))
            assertEquals(listOf("A93-closure"), fallback.asked)
            assertNull(FixtureAutobahnClient(null, fallback).fetch("A3", RoadEventType.WARNING))
        } finally {
            dir.deleteRecursively()
        }
    }
}
