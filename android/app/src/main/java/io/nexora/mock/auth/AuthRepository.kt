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
    val administratorId: Long? = null,
)

internal sealed interface AuthState {
    data object Restoring : AuthState
    data class Unpaired(val reason: String? = null) : AuthState
    data class ConnectionLost(val reason: String) : AuthState
    data class SignedOut(val reason: String? = null) : AuthState
    data class SignedIn(val account: AdministratorAccount, val session: AuthSession) : AuthState
}

internal data class AuthResult(val success: Boolean, val message: String)

internal interface AuthRepository {
    val state: StateFlow<AuthState>
    suspend fun refresh(): AuthState
    suspend fun signOut(sessionId: String): AuthResult
    suspend fun signIn(username: String, password: String, remember: Boolean): AuthResult
}
