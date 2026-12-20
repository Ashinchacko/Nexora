package io.nexora.mock.files.live

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFilesClientTest {
    @Test fun catalogPreservesDisplayMetadataAndUnavailableCapacity() = runBlocking {
        val client = LiveFilesClient { path, body ->
            assertEquals("files/locations", path)
            assertNull(body)
            JSONObject(
                """{"locations":[
                    {"id":"pool","name":"General Storage","mount_path":"/Storage/main","fs_type":"btrfs",
                     "used_bytes":0,"total_bytes":5000000000,"raid":"RAID1","read_only":false,"system":false},
                    {"id":"system","name":"System","mount_path":"/","fs_type":"ext4",
                     "used_bytes":null,"total_bytes":null,"raid":"","read_only":true,"system":true}],
                    "quick_access":[{"label":"Photos","location_id":"pool","path":"Media/Photos"}]}""",
            )
        }

        val catalog = client.locations()
        assertEquals(
            listOf(
                LiveLocation("pool", "General Storage", "/Storage/main", "btrfs", 0L, 5_000_000_000, "RAID1", false, false),
                LiveLocation("system", "System", "/", "ext4", null, null, null, true, true),
            ),
            catalog.locations,
        )
        assertEquals(listOf(LiveShortcut("Photos", FileTarget("pool", "Media/Photos"))), catalog.quickAccess)
        assertNull(catalog.storageOverview)
    }

    @Test fun catalogDecodesSystemMountsAndPartitionsWithoutOpeningThem() = runBlocking {
        val client = LiveFilesClient { _, _ -> JSONObject(
            """{"locations":[],"quick_access":[],"storage_overview":{
               "mounts":[{"path":"/","fs_type":"btrfs","total_bytes":128000,"used_bytes":256},
                         {"path":"/home","fs_type":"btrfs","total_bytes":null,"used_bytes":null}],
               "drives":[{"name":"sdd","model":"System SSD","size_bytes":130000,"mounts":[],
                          "partitions":[{"name":"sdd1","mounts":[]},{"name":"sdd2","mounts":["/","/home"]}]}]}}""",
        ) }

        val result = client.locations()
        val overview = requireNotNull(result.storageOverview)
        assertTrue(result.locations.isEmpty())
        assertEquals(listOf("/", "/home"), overview.mounts.map { it.path })
        assertEquals(128_000L, overview.mounts.first().totalBytes)
        assertNull(overview.mounts.last().usedBytes)
        assertEquals(listOf(LivePartition("sdd1", emptyList()), LivePartition("sdd2", listOf("/", "/home"))),
            overview.drives.single().partitions)
    }

    @Test fun listEncodesIndependentQueryValuesAndCarriesTheOpaqueCursor() = runBlocking {
        val client = LiveFilesClient { path, body ->
            assertEquals(
                "files/list?location_id=pool%26id&path=Media%2FM%C3%BCnchen+%2B+%231&sort=modified" +
                    "&descending=true&hidden=true&cursor=opaque%2Btoken%2F%3D%26",
                path,
            )
            assertNull(body)
            JSONObject(
                """{"directory":{"name":"München + #1","path":"Media/München + #1","type":"directory",
                    "size_bytes":0,"modified_ms":0,"permissions":"755"},
                    "entries":[{"name":"photo.png","path":"Media/München + #1/photo.png","type":"file",
                    "size_bytes":4194304000,"modified_ms":1796736000000,"permissions":"644"}],
                    "next_cursor":"server-page-2","writable":false}""",
            )
        }

        val page = client.list(
            FileTarget("pool&id", "Media/München + #1"),
            order = FileOrder.Modified,
            descending = true,
            hidden = true,
            cursor = "opaque+token/=&",
        )
        assertTrue(page.directory.directory)
        assertFalse(page.writable)
        assertEquals("server-page-2", page.nextCursor)
        assertEquals(
            LiveEntry("photo.png", "Media/München + #1/photo.png", false, 4_194_304_000, 1_796_736_000_000, "644"),
            page.entries.single(),
        )
    }

    @Test fun rootListAndInfoUseAnExplicitEmptyRelativePath() = runBlocking {
        val calls = mutableListOf<String>()
        val root = """{"name":"System","path":"","type":"directory","size_bytes":0,"modified_ms":0,"permissions":"755"}"""
        val client = LiveFilesClient { path, body ->
            calls += path
            assertNull(body)
            if (path.startsWith("files/list")) {
                JSONObject("""{"directory":$root,"entries":[],"next_cursor":null,"writable":false}""")
            } else {
                JSONObject("""{"entry":$root}""")
            }
        }
        val target = FileTarget("system")
        val page = client.list(target)
        assertNull(page.nextCursor)
        assertTrue(page.entries.isEmpty())
        assertEquals(page.directory, client.info(target))
        assertEquals(
            listOf("files/list?location_id=system&path=&sort=name&descending=false&hidden=false", "files/info?location_id=system&path="),
            calls,
        )
    }

    @Test fun createAndRenamePreserveRelativePathsAndNamesInJson() = runBlocking {
        val calls = mutableListOf<String>()
        val client = LiveFilesClient { path, body ->
            calls += path
            val payload = requireNotNull(body)
            assertEquals("pool", payload.getString("location_id"))
            when (path) {
                "files/mkdir" -> {
                    assertEquals("", payload.getString("path"))
                    assertEquals("Photos #1", payload.getString("name"))
                }
                "files/rename" -> {
                    assertEquals("Photos #1", payload.getString("path"))
                    assertEquals("München", payload.getString("name"))
                }
                else -> error("Unexpected mutation route")
            }
            val name = payload.getString("name")
            JSONObject("""{"entry":{"name":"$name","path":"$name","type":"directory","size_bytes":0,"modified_ms":0,"permissions":"2755"}}""")
        }
        val created = client.mkdir(FileTarget("pool"), "Photos #1")
        assertEquals("Photos #1", created.path)
        val renamed = client.rename(FileTarget("pool", created.path), "München")
        assertEquals("München", renamed.path)
        assertEquals("2755", renamed.permissions)
        assertEquals(listOf("files/mkdir", "files/rename"), calls)
    }

    @Test fun malformedPayloadsAreDistinctFromTransportFailures() = runBlocking {
        val target = FileTarget("pool", "file")
        val invalids = listOf(
            """{"entry":{}}""",
            """{"entry":{"name":"file","path":"file","type":"symlink","size_bytes":0,"modified_ms":0,"permissions":"644"}}""",
            """{"entry":{"name":"file","path":"file","type":"file","size_bytes":"10","modified_ms":0,"permissions":"644"}}""",
            """{"entry":{"name":"file","path":"file","type":"file","size_bytes":10,"modified_ms":0.5,"permissions":"644"}}""",
        )
        invalids.forEach { payload ->
            val client = LiveFilesClient { _, _ -> JSONObject(payload) }
            assertEquals("invalid_response", failure { client.info(target) }.code)
        }

        val disconnected = LiveFilesFailure("disconnected", "Server unavailable")
        assertSame(disconnected, failure { LiveFilesClient { _, _ -> throw disconnected }.info(target) })
    }

    @Test fun newNamesFollowServerRulesAndInvalidNamesNeverReachTransport() = runBlocking {
        assertTrue(validLiveFileName(".hidden"))
        assertTrue(validLiveFileName("internal space"))
        assertTrue(validLiveFileName("a".repeat(255)))
        assertTrue(validLiveFileName("é".repeat(127) + "a"))
        val invalid = listOf("", ".", "..", "a/b", "a\\b", " a", "a ", "a\u0000", "a\u0085", "\uD800", "é".repeat(128))
        val client = LiveFilesClient { _, _ -> error("Invalid names must fail before transport") }
        invalid.forEach { name ->
            assertFalse(validLiveFileName(name))
            assertEquals("invalid_name", failure { client.mkdir(FileTarget("pool"), name) }.code)
        }
    }

    private suspend fun failure(block: suspend () -> Unit): LiveFilesFailure {
        try {
            block()
        } catch (failure: LiveFilesFailure) {
            return failure
        }
        error("Expected a Files failure")
    }
}
