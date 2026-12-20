package io.nexora.mock.files.live

import io.nexora.mock.ssh.SudoPasswordRejection
import io.nexora.mock.ssh.filesAdminStatusCommand
import io.nexora.mock.ssh.filesAdminSubmitCommand
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AdminFilesTest {
    private val id = "45a0a684-36fb-4d16-9d2e-47f15069604d"
    private val prompt = "[NEXORA_SUDO_0123456789abcdef0123456789abcdef]"

    @Test
    fun shellReceivesOneEncodedArgumentAndStatusAcceptsOnlyAnId() {
        val path = "/O'Brien 世界 \$(sample)"
        val request = AdminFileRequest(
            AdminFileChange(AdminFileOperation.CreateFolder, FileTarget("root"), name = path.drop(1)),
            path, 23, parentIdentity = "123:456",
        )
        val command = filesAdminSubmitCommand(request.encode(id), prompt)
        val prefix = "/usr/bin/env LC_ALL=C /usr/bin/sudo -k -S -p '$prompt' -- /usr/local/bin/nexora-files-admin submit "
        assertTrue(command.startsWith(prefix))
        val argument = command.removePrefix(prefix)
        assertTrue(argument.matches(Regex("[A-Za-z0-9_-]+")))
        val json = JSONObject(Base64.getUrlDecoder().decode(argument).toString(Charsets.UTF_8))
        assertEquals(path, json.getString("path"))
        assertEquals(id, json.getString("jobId"))
        assertEquals("mkdir", json.getString("op"))
        assertEquals("123:456", json.getString("parentIdentity"))
        assertEquals(23L, json.getLong("mountId"))
        assertFalse(json.has("identity"))
        assertEquals("/usr/local/bin/nexora-files-admin status $id", filesAdminStatusCommand(id))
        assertThrows(IllegalArgumentException::class.java) { filesAdminStatusCommand("$id; echo") }
        assertThrows(IllegalArgumentException::class.java) { filesAdminSubmitCommand(byteArrayOf(1), "'; echo") }
    }

    @Test
    fun administrativePermissionsStayWithinReviewedScratchAndDataPaths() {
        assertTrue(adminCreationParent("/"))
        assertTrue(adminCreationParent("/etc"))
        assertFalse(adminItemPath("/etc"))
        assertTrue(adminItemPath("/etc/scratch/project"))
        assertTrue(adminItemPath("/opt/scratch/project"))
        assertTrue(adminItemPath("/var/local/project"))
        assertTrue(adminItemPath("/Storage/temp/project"))
        assertFalse(adminItemPath("/"))
        assertFalse(adminItemPath("/usr/bin/tool"))
        assertFalse(adminItemPath("/etc/ssh/config"))
        assertFalse(adminItemPath("/home/owner"))
        assertFalse(adminItemPath("/home/owner/.config/settings"))
        assertFalse(adminItemPath("/Storage/temp/backups"))
    }

    @Test
    fun deletionCanOfferSudoForRegularEntriesWithoutOrdinaryDirectoryWriteAccess() {
        assertTrue(canOfferFileDeletion(RemoteEntryKind.File, ordinary = false, administrator = adminItemPath("/example.txt")))
        assertTrue(canOfferFileDeletion(RemoteEntryKind.Directory, ordinary = false, administrator = adminItemPath("/Storage/temp/example")))
        assertFalse(canOfferFileDeletion(RemoteEntryKind.File, ordinary = false, administrator = adminItemPath("/etc/ssh/config")))
        assertTrue(canOfferFileDeletion(RemoteEntryKind.Link, ordinary = true, administrator = false))
        assertFalse(canOfferFileDeletion(RemoteEntryKind.Link, ordinary = false, administrator = true))
        assertFalse(canOfferFileDeletion(RemoteEntryKind.Other, ordinary = true, administrator = true))
    }

    @Test
    fun anExplicitSudoPasswordErrorIsDistinctFromAnUnconfirmedCommand() {
        val detected = SudoPasswordRejection(prompt)
        "${prompt}Sorry, try again.\nsudo: 1 incorrect password attempt\n".forEach { detected.feed(it.code) }
        assertTrue(detected.confirmed)
        val oneAttempt = SudoPasswordRejection(prompt)
        "sudo: 1 incorrect password attempt\n".forEach { oneAttempt.feed(it.code) }
        assertTrue(oneAttempt.confirmed)
        val unknown = SudoPasswordRejection(prompt)
        "helper: incorrect password attempts logged\nsudo: connection interrupted\n"
            .forEach { unknown.feed(it.code) }
        assertFalse(unknown.confirmed)
    }

    @Test
    fun jobsBindReceiptToTheReviewedRequest() {
        val expected = LiveFileJob(id, "unconfirmed", "move", null, 0, source = "/src", destination = "/dest",
            administrator = true)
        val job = JSONObject().put("jobId", id).put("status", "succeeded").put("op", "move")
            .put("path", "/src").put("destination", "/dest")
        val response = JSONObject().put("ok", true).put("job", job)
        assertEquals("succeeded", adminFileReply(response.toString()).adminFileJob(expected)?.state)
        assertNull(response.adminFileJob(expected.copy(destination = "/changed")))
        assertNull(response.adminFileJob(expected.copy(operation = "copy")))
        job.put("status", "pending-ish")
        assertNull(response.adminFileJob(expected))
        val missing = assertThrows(LiveFilesFailure::class.java) {
            adminFileReply("""{"ok":false,"code":"missing","message":"Receipt not found."}""")
        }
        assertEquals("not_found", missing.code)
        val ambiguous = assertThrows(LiveFilesFailure::class.java) {
            adminFileReply("""{"message":"Receipt not found."}""")
        }
        assertEquals("invalid_response", ambiguous.code)
    }

    @Test
    fun aclRemovalOmitsModeAndRetainsReviewedItemIdentity() {
        val change = AdminFileChange(AdminFileOperation.Acl, FileTarget("root", "scratch"), aclType = "group", aclId = 42)
        val remove = AdminFileRequest(change, "/scratch", 5, identity = "mount:item").encode(id)
        val entry = JSONObject(remove.toString(Charsets.UTF_8))
        assertEquals("acl", entry.getString("op"))
        assertEquals("group", entry.getString("aclType"))
        assertEquals(42L, entry.getLong("aclId"))
        assertEquals("mount:item", entry.getString("identity"))
        assertFalse(entry.has("aclMode"))
        assertFalse(entry.has("recursive"))
        val deny = AdminFileRequest(change.copy(aclMode = "---"), "/scratch", 5, identity = "mount:item").encode(id)
        assertEquals("---", JSONObject(deny.toString(Charsets.UTF_8)).getString("aclMode"))
    }
}
