package io.nexora.mock.auth

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class MockAuthRepositoryTest {
    private class MemoryStorage(var encoded: String? = null) : MockAuthStore {
        var allowWrite = true
        override fun read() = encoded
        override fun write(value: String): Boolean {
            if (!allowWrite) return false
            encoded = value
            return true
        }
    }

    private class Fixture {
        val store = MemoryStorage()
        var clock = 1_000L
        val auth = build()
        fun build(debug: Boolean = true) = MockAuthRepository(store, debug) { clock }
    }

    private suspend fun MockAuthRepository.signInAdmin(remember: Boolean = false): AuthState.SignedIn {
        assertTrue(signIn("admin", "admin123", remember, serverAvailable = true).success)
        return state.value as AuthState.SignedIn
    }

    @Test
    fun onlyTheDevelopmentAdministratorIsSeededAndIncorrectCredentialsAreRejected() = runBlocking {
        val f = Fixture()
        assertTrue(f.auth.refresh() is AuthState.SignedOut)
        assertFalse(f.auth.signIn("alex", "admin123", false, true).success)
        assertFalse(f.auth.signIn("admin", "wrong", false, true).success)
        assertTrue(f.auth.signIn("admin", "admin123", false, false).message.contains("unavailable"))
        val admin = f.auth.signInAdmin()
        assertEquals(listOf("admin"), f.auth.administrators(admin.session.id).map { it.username })
        val data = requireNotNull(f.store.encoded)
        assertFalse(data.contains("admin123"))
        assertEquals(32, JSONObject(data).getJSONArray("admins").getJSONObject(0).getString("salt").length)
        assertEquals(0, JSONObject(data).getJSONArray("sessions").length())
        val outsideDebug = f.build(false)
        assertFalse(outsideDebug.signIn("admin", "admin123", true, true).success)
        assertFalse(outsideDebug.hasCurrentAccess())
    }

    @Test
    fun rememberedSessionSurvivesRecreationAndExpiresAtItsDeadline() = runBlocking {
        val f = Fixture()
        val first = f.auth.signInAdmin(remember = true)
        val restored = f.build()
        assertEquals(first, restored.refresh())
        f.clock = first.session.expiresAt - 1
        assertTrue(restored.hasCurrentAccess())
        f.clock++
        assertFalse(restored.hasCurrentAccess())
        assertTrue(restored.refresh() is AuthState.SignedOut)
        assertTrue(restored.administrators(first.session.id).isEmpty())
        f.clock--
        assertTrue(f.build().refresh() is AuthState.SignedOut)
    }

    @Test
    fun deviceOnlySessionAndLogoutDoNotRestore() = runBlocking {
        val f = Fixture()
        val temporary = f.auth.signInAdmin()
        assertTrue(f.build().refresh() is AuthState.SignedOut)
        assertTrue(f.auth.signOut(temporary.session.id).success)
        val remembered = f.auth.signInAdmin(remember = true)
        assertTrue(f.auth.signOut(remembered.session.id).success)
        assertTrue(f.build().refresh() is AuthState.SignedOut)
        assertTrue(f.auth.administrators(remembered.session.id).isEmpty())
    }

    @Test
    fun newAdministratorMustChangeTemporaryPasswordBeforeAccess() = runBlocking {
        val f = Fixture()
        val admin = f.auth.signInAdmin()
        assertTrue(f.auth.add(admin.session.id, "Alex", "Alex", "temporary-123", true).success)
        assertFalse(f.auth.add(admin.session.id, "Another Alex", "alex", "long-enough", false).success)
        assertTrue(f.auth.switchAccount(admin.session.id).success)
        assertTrue(f.auth.signIn("ALEX", "temporary-123", true, true).success)
        val pending = f.auth.state.value as AuthState.PasswordChangeRequired
        assertEquals(pending, f.build().refresh())
        assertFalse(f.auth.hasCurrentAccess())
        assertTrue(f.auth.administrators(pending.session.id).isEmpty())
        assertFalse(f.auth.add(pending.session.id, "Sam", "sam", "long-enough", false).success)
        assertFalse(f.auth.changePassword(pending.session.id, "wrong", "replacement-456").success)
        assertTrue(f.auth.changePassword(pending.session.id, "temporary-123", "replacement-456").success)
        assertTrue(f.auth.hasCurrentAccess())
        assertTrue(f.auth.signOut(pending.session.id).success)
        assertFalse(f.auth.signIn("alex", "temporary-123", false, true).success)
        assertTrue(f.auth.signIn("alex", "replacement-456", false, true).success)
    }

    @Test
    fun sensitiveActionsRequireTheCurrentAdministratorAndKeepAnActiveAccount() = runBlocking {
        val f = Fixture()
        val admin = f.auth.signInAdmin()
        val id = admin.session.id
        assertFalse(f.auth.setEnabled(id, admin.account.id, false).success)
        assertFalse(f.auth.remove(id, admin.account.id).success)
        assertFalse(f.auth.add("wrong-session", "Alex", "alex", "temporary-123", false).success)
        assertTrue(f.auth.add(id, "Alex", "alex", "temporary-123", false).success)
        val alex = f.auth.administrators(id).single { it.username == "alex" }
        assertTrue(f.auth.edit(id, alex.id, "Alex Morgan", "amorgan").success)
        assertFalse(f.auth.remove(id, admin.account.id).success)
        assertTrue(f.auth.setEnabled(id, alex.id, false).success)
        assertTrue(f.auth.switchAccount(id).success)
        assertTrue(f.auth.signIn("amorgan", "temporary-123", false, true).message.contains("disabled"))
        val recovered = f.auth.signInAdmin()
        assertTrue(f.auth.setEnabled(recovered.session.id, alex.id, true).success)
        assertTrue(f.auth.resetPassword(recovered.session.id, alex.id, "replacement-456", false).success)
        assertTrue(f.auth.remove(recovered.session.id, alex.id).success)
        val retained = MockAuthLedger.decode(requireNotNull(f.store.encoded)).accounts.single { it.account.id == alex.id }
        assertTrue(retained.removed)
        assertEquals("Alex Morgan", retained.account.displayName)
        assertNull(retained.password)
        assertTrue(f.auth.administrators(recovered.session.id).none { it.id == alex.id })
    }

    @Test
    fun switchingNeverRestoresTheOldAccountAndOtherSessionsCanBeRevoked() = runBlocking {
        val f = Fixture()
        val prior = f.auth.signInAdmin(remember = true)
        assertTrue(f.auth.switchAccount(prior.session.id).success)
        assertTrue(f.build().refresh() is AuthState.SignedOut)
        val current = f.auth.signInAdmin()
        assertEquals(2, f.auth.sessions(current.session.id).size)
        assertTrue(f.auth.administrators(prior.session.id).isEmpty())
        assertTrue(f.auth.revokeSessions(current.session.id, current.account.id).success)
        assertEquals(listOf(current.session), f.auth.sessions(current.session.id))
        assertTrue(f.auth.revokeSession(current.session.id, current.session.id).success)
        assertFalse(f.auth.hasCurrentAccess())
    }

    @Test
    fun concurrentRequestsDoNotCreateDuplicateSessionsOrPublishFailedWrites() = runBlocking {
        val f = Fixture()
        f.auth.refresh()
        val a = async { f.auth.signIn("admin", "admin123", true, true) }
        val b = async { f.auth.signIn("admin", "admin123", true, true) }
        assertEquals(1, listOf(a.await(), b.await()).count { it.success })
        val signedIn = f.auth.state.value as AuthState.SignedIn
        f.store.allowWrite = false
        assertFalse(f.auth.add(signedIn.session.id, "Alex", "alex", "temporary-123", false).success)
        assertFalse(f.auth.signOut(signedIn.session.id).success)
        assertEquals(listOf("admin"), f.auth.administrators(signedIn.session.id).map { it.username })
        assertEquals(signedIn, f.auth.state.value)
    }

    @Test
    fun unknownLegacyLedgerIsRetainedWithoutPromotingAnyAccounts() = runBlocking {
        val legacy = """{"version":0,"users":[{"username":"user","role":"standard"}]}"""
        val store = MemoryStorage(legacy)
        val auth = MockAuthRepository(store, development = true)
        assertTrue(auth.refresh() is AuthState.SignedOut)
        assertFalse(auth.signIn("admin", "admin123", true, true).success)
        assertFalse(auth.signIn("user", "password-123", true, true).success)
        assertEquals(legacy, store.encoded)
    }
}
