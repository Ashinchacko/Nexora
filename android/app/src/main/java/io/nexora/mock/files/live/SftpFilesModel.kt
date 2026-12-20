package io.nexora.mock.files.live

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import io.nexora.mock.StorageUiState
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Credentials unlock a single verified Files scope until the app leaves the foreground. */
internal class SftpFilesModel(application: Application) : AndroidViewModel(application) {
    private data class Scope(val sessionId: String, val pairing: Pairing)
    private var pending: Scope? = null
    private var unlocked: Scope? = null
    private var documentPicker: SftpFilesClient? = null
    val hasActiveTransfers: Boolean get() = mutableClient.value?.phoneTransfers?.active == true
    private val mutableUnlocked = MutableStateFlow(false)
    val isUnlocked = mutableUnlocked.asStateFlow()
    private val mutableClient = MutableStateFlow<SftpFilesClient?>(null)
    val client = mutableClient.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()

    fun request(sessionId: String, pairing: Pairing): Boolean {
        if (pairing.ssh == null || pending != null) return false
        pending = Scope(sessionId, pairing)
        mutableError.value = null
        return true
    }

    fun complete(ok: Boolean, sessionId: String?, pairing: Pairing?) {
        val request = pending
        pending = null
        if (request == null || request.sessionId != sessionId || request.pairing != pairing) return
        if (ok) {
            unlocked = request
            mutableUnlocked.value = true
        } else mutableError.value = "Device authentication was canceled."
    }

    fun promptUnavailable() {
        pending = null
        mutableError.value = "Set an Android screen lock to unlock Files."
    }

    fun bind(
        sessionId: String, pairing: Pairing, access: () -> Boolean, storage: () -> StorageUiState,
    ) {
        val scope = Scope(sessionId, pairing)
        if (unlocked != scope || !access()) return
        if (mutableClient.value?.let { it.sessionId == sessionId && it.pairing == pairing } == true) return
        mutableClient.value?.close()
        val application: Application = getApplication()
        val queue = PhoneTransferQueue(application, pairing, access) {
            mutableClient.value?.takeIf { it.pairing == pairing && it.sessionId == sessionId }?.phoneTransferChanged()
        }
        mutableClient.value = SftpFilesClient(sessionId, pairing, SshTransport(application), access, storage,
            phoneTransfers = queue, receipts = ServerFileReceipts(application, pairing))
    }

    fun clear(preservePrompt: Boolean = false) {
        if (!preservePrompt) pending = null
        unlocked = null
        documentPicker = null
        mutableUnlocked.value = false
        mutableClient.value?.close()
        mutableClient.value = null
        mutableError.value = null
    }

    fun beginDocumentPicker(active: FilesDataSource): Boolean {
        val client = mutableClient.value ?: return false
        if (client !== active || documentPicker != null) return false
        documentPicker = client
        return true
    }

    fun endDocumentPicker(active: FilesDataSource): Boolean {
        val picking = documentPicker ?: return false
        if (picking !== active || mutableClient.value !== picking) return false
        documentPicker = null
        picking.resume()
        return true
    }

    fun leaveForeground() {
        val picking = documentPicker
        if (picking != null && picking === mutableClient.value) picking.pause()
        else if (hasActiveTransfers) mutableClient.value?.pause()
        else clear(preservePrompt = true)
    }

    fun temporarilyOffline(cachedSessionId: String?) {
        if (cachedSessionId != null && unlocked?.sessionId == cachedSessionId) mutableClient.value?.pause()
        else clear()
    }

    fun enterForeground() {
        if (documentPicker == null) mutableClient.value?.resume()
    }

    fun retainPairing(pairing: Pairing?) {
        if (unlocked?.let { it.pairing != pairing } == true || pending?.let { it.pairing != pairing } == true) clear()
    }

    override fun onCleared() = clear()
}
