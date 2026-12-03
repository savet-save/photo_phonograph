package com.photophonograph.app.ui.nearby

import android.app.Application
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.photophonograph.app.PhotoApp
import com.photophonograph.app.R
import com.photophonograph.app.data.library.PhotoStore
import com.photophonograph.app.utils.ResourceArgumentException
import com.photophonograph.app.utils.ResourceIOException
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class NearbyShareViewModel(application: Application) : AndroidViewModel(application) {
    data class State(
        val status: String,
        val offer: ShareInvite? = null,
        val qr: ShareQr? = null,
        val waitingForSender: Boolean = false,
        val confirmation: ShareInvite? = null,
        val peers: List<WifiP2pDevice> = emptyList(),
        val completed: Int = 0,
        val finished: Boolean = false,
        val restartable: Boolean = false,
    )

    private val app = application as PhotoApp
    private val mutableState = MutableStateFlow(State(status = app.getString(R.string.nearby_preparing)))
    val state = mutableState.asStateFlow()
    private var wifi: WifiDirect? = null
    private var socket: TransferSocket? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private var work: Job? = null
    private var connectionTimeout: Job? = null
    private var ids = emptyList<String>()
    private var invitation: ShareQr? = null
    private var approvedInvitation = false
    private var configured = false
    private var stopped = false
    private var initialStartIssued = false

    fun configure(photoIds: List<String>) {
        if (configured) return
        configured = true
        ids = photoIds
    }

    fun start() {
        if (work?.isActive == true || wifi != null || state.value.completed > 0) return
        if (invitation?.isCurrent() == false) {
            invitation = null
            approvedInvitation = false
            showFailure(app.getString(R.string.qr_expired_retry_sender))
            return
        }
        stopped = false
        mutableState.value = State(status = app.getString(R.string.nearby_preparing), offer = invitation?.invite)
        val transport = TransferSocket()
        socket = transport
        work = viewModelScope.launch {
            var workspace: File? = null
            try {
                val directory = withContext(Dispatchers.IO) {
                    app.cache.workspace("nearby-").also { workspace = it }
                }
                val files = if (ids.isEmpty()) emptyList() else prepareFiles(ids, directory)
                val offer = if (files.isEmpty()) null else ShareInvite(
                    ShareInvite.newToken(),
                    listOf(Build.MANUFACTURER, Build.MODEL).joinToString(" ").trim().take(80).ifEmpty { app.getString(R.string.fallback_device_name) },
                    files.size, files.sumOf { it.length() },
                )
                val connection = CompletableDeferred<Pair<WifiP2pInfo, String?>>()
                val direct = WifiDirect(app,
                    peers = { if (offer != null) mutableState.update { state -> state.copy(peers = it) } },
                    connected = { info, groupInterface ->
                        mutableState.update { it.copy(waitingForSender = false) }
                        connection.complete(info to groupInterface)
                    },
                    disconnected = {
                        val state = state.value
                        if (state.completed != state.offer?.count) stop(app.getString(R.string.wifi_direct_disconnected))
                    },
                    error = { stop(it) },
                )
                wifi = direct
                mutableState.value = State(
                    status = when {
                        offer != null -> app.getString(R.string.manual_send_instruction, app.getString(R.string.receive_phonograph_photos))
                        invitation != null -> app.getString(R.string.finding_qr_device)
                        else -> app.getString(R.string.waiting_for_sender)
                    },
                    offer = offer ?: invitation?.invite,
                    waitingForSender = offer == null && invitation == null,
                )
                if (offer != null) {
                    val qr = ShareQr(offer, System.currentTimeMillis() + ShareQr.LIFETIME_MS)
                    direct.advertise(offer.token) {
                        if (!connection.isCompleted) mutableState.update { it.copy(qr = qr) }
                    }
                    direct.discoverPeers()
                    startConnectionTimeout(ShareQr.LIFETIME_MS)
                } else if (invitation != null) {
                    direct.findSender(checkNotNull(invitation).invite.token, ::connect)
                    startConnectionTimeout(message = app.getString(R.string.qr_device_not_found))
                } else {
                    direct.discoverPeers()
                }

                val (info, groupInterface) = connection.await()
                connectionTimeout?.cancel()
                mutableState.update { it.copy(status = app.getString(R.string.connecting_transfer_service), peers = emptyList(), qr = null) }
                withContext(Dispatchers.IO) {
                    transfer(transport.open(info, groupInterface), directory, offer, files)
                }
                mutableState.update { it.copy(status = if (offer != null) app.getString(R.string.send_complete) else app.getString(R.string.receive_complete), finished = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("PhotoPhonograph", "Nearby transfer failed", error)
                val message = when (error) {
                    is ResourceArgumentException -> app.getString(error.messageRes)
                    is ResourceIOException -> app.getString(error.messageRes)
                    is IllegalArgumentException, is ShareFailure -> error.message ?: app.getString(R.string.photo_transfer_failed)
                    is java.net.SocketTimeoutException -> app.getString(R.string.transfer_timed_out)
                    else -> app.getString(R.string.transfer_failed_advice)
                }
                showFailure(message)
            } finally {
                closeConnection()
                withContext(NonCancellable + Dispatchers.IO) { workspace?.let(app.cache::discard) }
            }
        }
    }

    fun receiveQr(incoming: ShareQr) {
        if (ids.isNotEmpty() || !state.value.waitingForSender || !incoming.isCurrent()) return
        mutableState.update { it.copy(waitingForSender = false, status = app.getString(R.string.reading_share_invitation)) }
        closeConnection()
        val previous = work
        viewModelScope.launch {
            previous?.cancelAndJoin()
            if (state.value.finished) return@launch
            invitation = incoming
            approvedInvitation = false
            mutableState.value = State(
                status = app.getString(R.string.scan_invitation_received), offer = incoming.invite, confirmation = incoming.invite
            )
        }
    }

    fun connect(device: WifiP2pDevice) {
        val direct = wifi ?: return
        mutableState.update { it.copy(status = app.getString(R.string.connecting_device_status, device.deviceName), peers = emptyList(), qr = null) }
        direct.connect(device)
        startConnectionTimeout()
    }

    fun answer(accept: Boolean): Boolean {
        decision?.let {
            mutableState.update { state -> state.copy(confirmation = null) }
            it.complete(accept)
            return false
        }
        if (state.value.confirmation == null) return false
        mutableState.update { it.copy(confirmation = null) }
        if (!accept) {
            invitation = null
            approvedInvitation = false
            return true
        }
        approvedInvitation = true
        initialStartIssued = true
        return true
    }

    fun needsInitialStart(): Boolean {
        if (initialStartIssued || !readyToStart()) return false
        initialStartIssued = true
        return true
    }

    private fun readyToStart() = state.value.confirmation == null && (invitation == null || approvedInvitation)

    fun stop(message: String = app.getString(R.string.transfer_cancelled)) {
        if (stopped || state.value.finished) return
        stopped = true
        closeConnection()
        work?.cancel()
        showFailure(message)
    }

    private fun startConnectionTimeout(
        timeoutMillis: Long = 40_000,
        message: String = app.getString(R.string.connection_timed_out),
    ) {
        connectionTimeout?.cancel()
        connectionTimeout = viewModelScope.launch {
            delay(timeoutMillis)
            stop(message)
        }
    }

    private fun closeConnection() {
        connectionTimeout?.cancel()
        connectionTimeout = null
        socket?.close()
        socket = null
        wifi?.close()
        wifi = null
        decision = null
    }

    private fun showFailure(message: String) {
        mutableState.update {
            val suffix = if (it.completed > 0) app.getString(R.string.transfer_partial_result, it.completed) else ""
            it.copy(status = message + suffix, qr = null, confirmation = null, waitingForSender = false,
                peers = emptyList(), finished = true, restartable = it.completed == 0 && readyToStart())
        }
    }

    private suspend fun prepareFiles(photoIds: List<String>, directory: File): List<File> {
        require(photoIds.size in 1..MAX_PHOTOS) { app.getString(R.string.share_photo_count_limit, MAX_PHOTOS) }
        var total = 0L
        return photoIds.mapIndexed { index, id ->
            mutableState.update { it.copy(status = app.getString(R.string.preparing_photo_progress, index + 1, photoIds.size)) }
            val slot = File(directory, "out-$index")
            withContext(Dispatchers.IO) { check(slot.mkdir()) }
            app.library.prepareNearbyShare(id, slot).also { file ->
                total += file.length()
                require(file.length() in 1..MAX_PHOTO_BYTES && total <= MAX_BATCH_BYTES) { app.getString(R.string.share_size_limit) }
            }
        }
    }

    private suspend fun transfer(socket: java.net.Socket, directory: File, offer: ShareInvite?, files: List<File>) {
        socket.soTimeout = 90_000
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = DataOutputStream(socket.getOutputStream().buffered())
        PhotoWire.handshake(input, output, offer != null)
        if (offer != null) {
            offer.write(output)
            output.flush()
            mutableState.update { it.copy(status = app.getString(R.string.waiting_for_confirmation)) }
            if (!input.readBoolean()) throw ShareFailure(app.getString(R.string.receiver_declined))
            files.forEachIndexed { index, file ->
                mutableState.update { it.copy(status = app.getString(R.string.sending_photo_progress, index + 1, files.size)) }
                output.writeUTF(file.name.take(240))
                PhotoWire.send(file, output)
                if (!input.readBoolean()) throw ShareFailure(app.getString(R.string.receiver_save_failed))
                mutableState.update { it.copy(completed = index + 1) }
            }
        } else {
            val incoming = ShareInvite.read(input)
            val accept = if (invitation != null) incoming == invitation?.invite && approvedInvitation else confirm(incoming)
            output.writeBoolean(accept)
            output.flush()
            if (!accept) throw ShareFailure(app.getString(R.string.receive_rejected_or_expired))
            var remaining = incoming.bytes
            repeat(incoming.count) { index ->
                mutableState.update { it.copy(status = app.getString(R.string.receiving_photo_progress, index + 1, incoming.count)) }
                val name = input.readUTF().substringAfterLast('/').substringAfterLast('\\')
                    .filterNot(Char::isISOControl).take(240).ifBlank { app.getString(R.string.nearby_photo_name, index + 1) }
                val file = File(directory, "incoming-$index")
                try {
                    remaining -= PhotoWire.receive(input, file, remaining)
                    require(index != incoming.count - 1 || remaining == 0L) { app.getString(R.string.received_size_mismatch) }
                    val result = app.library.import(Uri.fromFile(file), directory, name)
                    if (result !is PhotoStore.Import.Ready) throw ShareFailure(app.getString(R.string.incoming_format_unsupported))
                    app.library.add(result.draft)
                    result.draft.directory.deleteRecursively()
                    mutableState.update { it.copy(completed = index + 1) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    runCatching {
                        output.writeBoolean(false)
                        output.flush()
                    }
                    throw error
                } finally {
                    file.delete()
                }
                output.writeBoolean(true)
                output.flush()
            }
            // Keep the group alive until the sender has received the final save receipt.
            socket.soTimeout = 5000
            runCatching { input.read() }
        }
    }

    private suspend fun confirm(incoming: ShareInvite): Boolean = withContext(Dispatchers.Main.immediate) {
        val answer = CompletableDeferred<Boolean>()
        decision = answer
        mutableState.update { it.copy(status = app.getString(R.string.waiting_for_confirmation_short), offer = incoming, confirmation = incoming) }
        try {
            withTimeoutOrNull(60_000) { answer.await() } == true
        } finally {
            decision = null
            mutableState.update { it.copy(confirmation = null) }
        }
    }

    override fun onCleared() {
        closeConnection()
        super.onCleared()
    }

    private class ShareFailure(message: String) : Exception(message)
}
