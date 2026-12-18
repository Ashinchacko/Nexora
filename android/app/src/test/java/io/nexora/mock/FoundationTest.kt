package io.nexora.mock

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.CancellationException

class FoundationTest {
    private val sample get() = parseSnapshot(File("src/main/assets/nexora-snapshot-v1.json").readText())

    @Test fun repositorySuccessFailureAndCancellationRemainDistinct() {
        assertEquals(SnapshotState.Ready(sample), loadSnapshot { sample })
        assertEquals(SnapshotState.Unavailable, loadSnapshot { error("corrupt fixture") })
        try {
            loadSnapshot { throw CancellationException("cancel") }
            fail("Cancellation must not become a load error")
        } catch (_: CancellationException) { }
    }

    @Test fun freshnessClampsFutureReadingsAndUsesStrictThreshold() {
        assertEquals(0, DemoFreshness.age(Instant.parse("2030-01-01T00:00:00Z")).seconds)
        assertFalse(DemoFreshness.isStale(Instant.parse("2026-12-08T14:35:00Z")))
        assertTrue(DemoFreshness.isStale(Instant.parse("2026-12-08T14:34:59Z")))
    }

    @Test fun serviceQueriesCombineDescriptionStatusAndStableSorting() {
        val all = sample.services
        assertEquals(listOf("backup.service"), queryServices(all, ServiceQuery(" BACKUP ", "Failed")).map { it.name })
        assertEquals(listOf("sshd.service"), queryServices(all, ServiceQuery("secure SHELL")).map { it.name })
        assertTrue(queryServices(all, ServiceQuery("backup", "Running")).isEmpty())
        assertEquals("backup.service", queryServices(all, ServiceQuery(sort = ServiceSort.Status)).first().name)
        assertEquals(all.map { it.name }.sorted(), queryServices(all, ServiceQuery()).map { it.name })
        assertTrue(queryServices(emptyList(), ServiceQuery()).isEmpty())
        val unknown = ServiceReading("unknown", "", "Unavailable")
        assertEquals(listOf(unknown), queryServices(listOf(unknown), ServiceQuery(status = "Unavailable")))
    }

    @Test fun editingKeepsIdentityAndStateIsProfileScoped() {
        val a = ServerProfile("a", "Old", "old")
        assertEquals(ServerProfile("a", "New", "label"), a.edited(" New ", " label "))
        val query = ProfileScreenState(ServiceQuery(status = "Failed"), "/srv")
        val state = DashboardState(profile = a).withScreen(query)
        assertEquals(query, state.copy(profile = a.edited("New", "")).screen)
        assertEquals(ProfileScreenState(), state.copy(profile = ServerProfile("b", "Other", "")).screen)
        assertEquals(query, state.copy(profile = a).screen)
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankProfileNamesAreRejected() { ServerProfile("a", "Old", "").edited("  ", "") }

    @Test fun legacyPreferencesRetainValuesAndAcquireStableIdentityOnEdit() {
        val values = mutableMapOf<String, String?>("display_name" to "My existing server", "address" to "192.168.1.4:8080")
        val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> { values[args!![0] as String] = args[1] as String?; proxy }
                "apply" -> null
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        val preferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values.getOrDefault(args!![0] as String, args[1] as String?)
                "edit" -> editor
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
        val store = DemoProfileStore(preferences)
        val original = store.read()!!
        assertEquals("My existing server", original.name)
        assertEquals("192.168.1.4:8080", original.address)
        assertEquals(ServerProfile.DEMO_ID, original.id)
        assertEquals(original, store.read())
        store.save(original.edited("Renamed", original.address))
        assertEquals(ServerProfile.DEMO_ID, values["profile_id"])
        assertEquals("Renamed", store.read()!!.name)
        assertEquals(original.address, store.read()!!.address)
        values.remove("display_name")
        assertNull(store.read())
    }
}
