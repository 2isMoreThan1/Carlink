package com.carlink.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ClusterSessionRegistryTest {
    @Test
    fun aLiveSecondaryPicksUpTheRelayWhenThePrimaryCloses() {
        val calls = mutableListOf<String>()
        val availability = mutableListOf<Boolean>()
        val registry = ClusterSessionRegistry<String>(
            start = {
                calls += "start $it"
                true
            },
            stop = { calls += "stop $it" },
            publishAvailability = { availability += it },
        )

        registry.attach("main")
        registry.attach("cluster")
        assertEquals(listOf("start main"), calls)

        registry.detach("main")
        assertEquals("cluster", registry.primary)
        assertEquals(listOf("start main", "stop main", "start cluster"), calls)
        assertFalse(availability.contains(false))

        registry.detach("cluster")
        assertNull(registry.primary)
        assertEquals(false, availability.last())
    }

    @Test
    fun aSessionThatCannotOpenItsManagerDoesNotBlockAnotherSession() {
        val calls = mutableListOf<String>()
        val registry = ClusterSessionRegistry<String>(
            start = { it != "unavailable" },
            stop = { calls += it },
            publishAvailability = {},
        )

        registry.attach("unavailable")
        assertNull(registry.primary)
        registry.attach("ready")
        registry.detach("unavailable")
        assertEquals("ready", registry.primary)
        assertEquals(emptyList<String>(), calls)
    }
}
