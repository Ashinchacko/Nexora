package io.nexora.mock.auth

import android.content.Context
import android.content.pm.ApplicationInfo
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Offline authority for debug builds. These session IDs are never sent to a server. */
internal class MockAuthRepository(
    private val store: MockAuthStore,
    private val development: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) : AuthRepository, AdministratorManagementRepository {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<AuthState>(AuthState.Restoring)
    override val state = mutableState.asStateFlow()

    private var ledger: MockAuthLedger? = null
    private var currentSessionId: String? = null

    override suspend fun refresh(): AuthState = serialized {
        val data = load() ?: return@serialized state.value
        publish(data)
    }

    suspend fun hasAccess(): Boolean = refresh() is AuthState.SignedIn

    fun hasCurrentAccess(): Boolean {
        val active = state.value as? AuthState.SignedIn ?: return false
        return active.session.validAt(now())
    }

    override suspend fun signIn(username: String, password: String, remember: Boolean, serverAvailable: Boolean): AuthResult =
        serialized {
            val data = load() ?: return@serialized unavailable()
            if (publish(data) !is AuthState.SignedOut) return@serialized failure("Sign out before signing in again.")
            if (!serverAvailable) return@serialized failure("The server is currently unavailable.")
            if (password.isEmpty() || password.length > 128 || !validUsername(username.trim())) {
                return@serialized failure("Enter a valid username and password.")
            }
            val user = data.accounts.firstOrNull { !it.removed && it.account.username == normalized(username) }
            // Unknown accounts follow the same password work as known accounts.
            val verifier = user?.password ?: requireNotNull(data.accounts.first { !it.removed && it.account.enabled }.password)
            if (!MockPasswords.verifies(password, verifier) || user == null) {
                return@serialized failure("Username or password is incorrect.")
            }
            if (!user.account.enabled) return@serialized failure("This administrator account is disabled.")
            val issued = now()
            val session = AuthSession(
                UUID.randomUUID().toString(), user.account.id,
                issued + if (remember) REMEMBERED_LIFETIME else SESSION_LIFETIME, remember, issued,
            )
            val next = data.copy(
                sessions = data.sessions.filter { it.validAt(issued) } + session,
                rememberedSessionId = session.id.takeIf { remember },
            )
            commit(next, session.id, "Signed in.")
        }

    override suspend fun signOut(sessionId: String): AuthResult = serialized {
        val data = load() ?: return@serialized unavailable()
        if (sessionId != currentSessionId) return@serialized failure("This session has ended.")
        commit(data.withoutSessions { it.id == sessionId }, null, "Signed out.")
    }

    override suspend fun switchAccount(sessionId: String): AuthResult = serialized {
        val data = load() ?: return@serialized unavailable()
        if (sessionId != currentSessionId) return@serialized failure("This session has ended.")
        // Keep remembered session history available for revocation, without restoring it on this device.
        val inactive = data.withoutSessions { it.id == sessionId && !it.remembered }.copy(rememberedSessionId = null)
        commit(inactive, null, "Sign in with another administrator.")
    }

    override suspend fun administrators(actorSessionId: String): List<AdministratorAccount> = serialized {
        val data = load() ?: return@serialized emptyList()
        if (authorized(data, actorSessionId) == null) return@serialized emptyList()
        data.accounts.filterNot { it.removed }.map { it.account }
    }

    override suspend fun sessions(actorSessionId: String): List<AuthSession> = serialized {
        val data = load() ?: return@serialized emptyList()
        val actor = authorized(data, actorSessionId) ?: return@serialized emptyList()
        data.sessions.filter { it.accountId == actor.accountId && it.validAt(now()) }.sortedByDescending { it.issuedAt }
    }

    override suspend fun add(actorSessionId: String, displayName: String, username: String, password: String, requirePasswordChange: Boolean) =
        manage(actorSessionId) { data, _ ->
            validateIdentity(data, displayName, username)?.let { return@manage it }
            if (!validPassword(password)) return@manage passwordLength()
            val account = AdministratorAccount(
                UUID.randomUUID().toString(), displayName.trim(), normalized(username), true, requirePasswordChange,
            )
            val row = MockAdministrator(account, MockPasswords.create(password))
            commit(data.copy(accounts = data.accounts + row), actorSessionId, "Administrator created.")
        }

    override suspend fun edit(actorSessionId: String, accountId: String, displayName: String, username: String) =
        manageTarget(actorSessionId, accountId) { data, _, target ->
            validateIdentity(data, displayName, username, accountId)?.let { return@manageTarget it }
            val updated = target.copy(account = target.account.copy(displayName = displayName.trim(), username = normalized(username)))
            commit(data.replace(updated), actorSessionId, "Account updated.")
        }

    override suspend fun resetPassword(actorSessionId: String, accountId: String, password: String, requirePasswordChange: Boolean) =
        manageTarget(actorSessionId, accountId) { data, actor, target ->
            if (actor.accountId == accountId) return@manageTarget failure("Change your password in Account settings.")
            if (!validPassword(password)) return@manageTarget passwordLength()
            val updated = target.copy(
                account = target.account.copy(requirePasswordChange = requirePasswordChange),
                password = MockPasswords.create(password),
            )
            val next = data.replace(updated).withoutSessions { it.accountId == accountId }
            commit(next, actorSessionId, "Password reset. Existing sessions were revoked.")
        }

    override suspend fun revokeSessions(actorSessionId: String, accountId: String) =
        manageTarget(actorSessionId, accountId) { data, actor, _ ->
            commit(data.withoutSessions { it.accountId == accountId && it.id != actor.id }, actorSessionId, "Sessions revoked.")
        }

    override suspend fun setEnabled(actorSessionId: String, accountId: String, enabled: Boolean) =
        manageTarget(actorSessionId, accountId) { data, actor, target ->
            if (!enabled) guardAccountChange(data, actor, target)?.let { return@manageTarget it }
            val updated = target.copy(account = target.account.copy(enabled = enabled))
            val next = data.replace(updated).let {
                if (enabled) it else it.withoutSessions { session -> session.accountId == accountId }
            }
            commit(next, actorSessionId, if (enabled) "Account enabled." else "Account disabled.")
        }

    override suspend fun remove(actorSessionId: String, accountId: String) =
        manageTarget(actorSessionId, accountId) { data, actor, target ->
            guardAccountChange(data, actor, target)?.let { return@manageTarget it }
            val archived = target.copy(account = target.account.copy(enabled = false), password = null, removed = true)
            val next = data.replace(archived).withoutSessions { it.accountId == accountId }
            commit(next, actorSessionId, "Administrator removed.")
        }

    override suspend fun revokeSession(actorSessionId: String, sessionId: String) = manage(actorSessionId) { data, actor ->
        if (data.sessions.none { it.id == sessionId && it.accountId == actor.accountId && it.validAt(now()) }) {
            return@manage failure("That session has already ended.")
        }
        commit(data.withoutSessions { it.id == sessionId }, actorSessionId.takeUnless { it == sessionId }, "Session revoked.")
    }

    override suspend fun changePassword(actorSessionId: String, currentPassword: String, newPassword: String): AuthResult =
        serialized {
            val data = load() ?: return@serialized unavailable()
            val actor = authorized(data, actorSessionId, allowPasswordChange = true)
                ?: return@serialized failure("Sign in again to change your password.")
            val row = data.accounts.first { it.account.id == actor.accountId }
            if (!validPassword(newPassword)) return@serialized passwordLength()
            if (currentPassword.length > 128 || !MockPasswords.verifies(currentPassword, requireNotNull(row.password))) {
                return@serialized failure("Current password is incorrect.")
            }
            if (currentPassword == newPassword) return@serialized failure("Choose a different password.")
            val updated = row.copy(account = row.account.copy(requirePasswordChange = false), password = MockPasswords.create(newPassword))
            val next = data.replace(updated).withoutSessions { it.accountId == actor.accountId && it.id != actorSessionId }
            commit(next, actorSessionId, "Password changed.")
        }

    private suspend fun manage(actorSessionId: String, operation: (MockAuthLedger, AuthSession) -> AuthResult): AuthResult =
        serialized {
            val data = load() ?: return@serialized unavailable()
            val actor = authorized(data, actorSessionId) ?: return@serialized failure("Sign in as an active administrator.")
            operation(data, actor)
        }

    private suspend fun manageTarget(
        actorSessionId: String,
        accountId: String,
        operation: (MockAuthLedger, AuthSession, MockAdministrator) -> AuthResult,
    ): AuthResult = manage(actorSessionId) { data, actor ->
        val target = data.accounts.firstOrNull { it.account.id == accountId && !it.removed }
            ?: return@manage failure("Administrator account is unavailable.")
        operation(data, actor, target)
    }

    private fun authorized(data: MockAuthLedger, id: String, allowPasswordChange: Boolean = false): AuthSession? {
        val current = publish(data)
        val session = when (current) {
            is AuthState.SignedIn -> current.session
            is AuthState.PasswordChangeRequired -> current.session.takeIf { allowPasswordChange }
            else -> null
        }
        return session?.takeIf { it.id == id }
    }

    private fun guardAccountChange(data: MockAuthLedger, actor: AuthSession, target: MockAdministrator): AuthResult? {
        if (target.account.enabled && data.accounts.count { !it.removed && it.account.enabled } <= 1) {
            return failure("The last active administrator cannot be disabled or removed.")
        }
        if (actor.accountId == target.account.id) return failure("You cannot disable or remove your own account.")
        return null
    }

    private fun validateIdentity(data: MockAuthLedger, displayName: String, username: String, excludingId: String? = null): AuthResult? {
        if (displayName.trim().isEmpty() || displayName.trim().length > 80 || displayName.any(Char::isISOControl)) {
            return failure("Enter a display name up to 80 characters.")
        }
        if (!validUsername(username.trim())) {
            return failure("Use 2–32 letters, numbers, dots, dashes, or underscores for the username.")
        }
        if (data.accounts.any { !it.removed && it.account.id != excludingId && it.account.username == normalized(username) }) {
            return failure("That username is already in use.")
        }
        return null
    }

    private fun load(): MockAuthLedger? {
        ledger?.let { return it }
        if (!development) {
            mutableState.value = AuthState.SignedOut("Server authentication is unavailable in this build.")
            return null
        }
        return try {
            val data = store.read()?.let(MockAuthLedger::decode) ?: seed().also {
                check(store.write(it.encode()))
            }
            currentSessionId = data.rememberedSessionId
            ledger = data
            data
        } catch (_: Exception) {
            mutableState.value = AuthState.SignedOut("The local administrator store could not be opened.")
            null
        }
    }

    private fun publish(data: MockAuthLedger): AuthState {
        val id = currentSessionId
        val session = data.sessions.firstOrNull { it.id == id }
        val owner = data.accounts.firstOrNull { it.account.id == session?.accountId && !it.removed && it.account.enabled }
        val next = when {
            id == null -> state.value as? AuthState.SignedOut ?: AuthState.SignedOut()
            session == null || owner == null || !session.validAt(now()) -> {
                currentSessionId = null
                val expired = data.withoutSessions { it.id == id }
                if (data.rememberedSessionId != id || runCatching { store.write(expired.encode()) }.getOrDefault(false)) {
                    ledger = expired
                }
                AuthState.SignedOut("Your session ended. Sign in again.")
            }
            owner.account.requirePasswordChange -> AuthState.PasswordChangeRequired(owner.account, session)
            else -> AuthState.SignedIn(owner.account, session)
        }
        mutableState.value = next
        return next
    }

    private fun commit(next: MockAuthLedger, activeId: String?, message: String): AuthResult {
        if (!runCatching { store.write(next.encode()) }.getOrDefault(false)) {
            return failure("The change could not be saved. Try again.")
        }
        ledger = next
        currentSessionId = activeId
        if (activeId == null) mutableState.value = AuthState.SignedOut()
        else publish(next)
        return AuthResult(true, message)
    }

    private fun seed(): MockAuthLedger = MockAuthLedger(listOf(MockAdministrator(
        AdministratorAccount("demo-admin", "Administrator", DEMO_USERNAME, true, false),
        MockPasswords.create(DEMO_PASSWORD),
    )))

    private suspend fun <T> serialized(action: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { action() } }

    private fun MockAuthLedger.replace(record: MockAdministrator) =
        copy(accounts = accounts.map { if (it.account.id == record.account.id) record else it })

    private fun MockAuthLedger.withoutSessions(remove: (AuthSession) -> Boolean): MockAuthLedger {
        val retained = sessions.filterNot(remove)
        return copy(sessions = retained, rememberedSessionId = rememberedSessionId?.takeIf { id -> retained.any { it.id == id } })
    }

    private fun AuthSession.validAt(clock: Long) = clock in issuedAt until expiresAt
    private fun validPassword(value: String) = value.length in 10..128 && value.any { !it.isWhitespace() }
    private fun validUsername(value: String) = usernamePattern.matches(value)
    private fun normalized(value: String) = value.trim().lowercase(Locale.ROOT)
    private fun failure(message: String) = AuthResult(false, message)
    private fun passwordLength() = failure("Use a password of 10–128 characters.")
    private fun unavailable() = failure((state.value as? AuthState.SignedOut)?.reason ?: "Authentication is unavailable.")

    companion object {
        const val DEMO_USERNAME = "admin"
        const val DEMO_PASSWORD = "admin123"
        private const val SESSION_LIFETIME = 60 * 60 * 1000L
        private const val REMEMBERED_LIFETIME = 7 * 24 * 60 * 60 * 1000L
        private val usernamePattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{1,31}")

        @Volatile private var instance: MockAuthRepository? = null

        fun forContext(context: Context): MockAuthRepository = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                MockAuthRepository(
                    PreferencesMockAuthStore(app), app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
                ).also { instance = it }
            }
        }
    }
}
