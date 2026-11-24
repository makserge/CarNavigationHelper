package com.smsoft.carnavigationhelper.data.network

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalNetworkPermissionTest {

    @Test
    fun requiredFromAndroid17() {
        // minSdk, Android 11 (the test phone) and the last release without the permission: no prompt, nothing changes
        assertFalse(LocalNetworkPermission.isRequired(26))
        assertFalse(LocalNetworkPermission.isRequired(30))
        assertFalse(LocalNetworkPermission.isRequired(36))
        // The first release with it, and later ones
        assertTrue(LocalNetworkPermission.isRequired(37))
        assertTrue(LocalNetworkPermission.isRequired(40))
    }

    @Test
    fun permissionIsThePlatformOne() {
        assertEquals(Manifest.permission.ACCESS_LOCAL_NETWORK, LocalNetworkPermission.PERMISSION)
    }

    // The permission can only be asked for if the manifest declares it: without the line Android 17 blocks every
    // connection to the add-on and from cyp for good, and nothing in the app says why
    @Test
    fun manifestDeclaresThePermission() {
        // Gradle runs the tests in the module folder; an IDE may run them from the project folder
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File)
            .first { it.isFile }
        val declared = Regex("""<uses-permission\s+android:name="([^"]+)"""")
            .findAll(manifest.readText())
            .map { it.groupValues[1] }
            .toSet()
        assertTrue(LocalNetworkPermission.PERMISSION in declared)
    }
}
