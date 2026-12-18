package io.nexora.mock.auth

import kotlinx.coroutines.flow.StateFlow

internal data class AdministratorAccount(
    val id: String,
    val displayName: String,
    val username: String,
    val enabled: Boolean,
    val requirePasswordChange: Boolean,
)

internal data class AuthSession(
    val id: String,
    val accountId: String,
    val expiresAt: Long,
    val remembered: Boolean,
    val issuedAt: Long = 0,
)

internal sealed interface AuthState {
    data object Restoring : AuthState
    data class SignedOut(val reason: String? = null) : AuthState
    data class PasswordChangeRequired(val account: AdministratorAccount, val session: AuthSession) : AuthState
    data class SignedIn(val account: AdministratorAccount, val session: AuthSession) : AuthState
}

internal data class AuthResult(val success: Boolean, val message: String)

internal interface SessionRepository {
    val state: StateFlow<AuthState>
    suspend fun refresh(): AuthState
    suspend fun signOut(sessionId: String): AuthResult
    suspend fun switchAccount(sessionId: String): AuthResult
}

internal interface AuthRepository : SessionRepository {
    suspend fun signIn(username: String, password: String, remember: Boolean, serverAvailable: Boolean): AuthResult
    suspend fun changePassword(actorSessionId: String, currentPassword: String, newPassword: String): AuthResult
}

internal interface AdministratorManagementRepository {
    suspend fun administrators(actorSessionId: String): List<AdministratorAccount>
    suspend fun sessions(actorSessionId: String): List<AuthSession>
    suspend fun add(actorSessionId: String, displayName: String, username: String, password: String, requirePasswordChange: Boolean): AuthResult
    suspend fun edit(actorSessionId: String, accountId: String, displayName: String, username: String): AuthResult
    suspend fun resetPassword(actorSessionId: String, accountId: String, password: String, requirePasswordChange: Boolean): AuthResult
    suspend fun revokeSessions(actorSessionId: String, accountId: String): AuthResult
    suspend fun setEnabled(actorSessionId: String, accountId: String, enabled: Boolean): AuthResult
    suspend fun remove(actorSessionId: String, accountId: String): AuthResult
    suspend fun changePassword(actorSessionId: String, currentPassword: String, newPassword: String): AuthResult
    suspend fun revokeSession(actorSessionId: String, sessionId: String): AuthResult
}
