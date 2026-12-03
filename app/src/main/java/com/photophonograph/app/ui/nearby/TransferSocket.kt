package com.photophonograph.app.ui.nearby

import android.net.wifi.p2p.WifiP2pInfo
import com.photophonograph.app.R
import com.photophonograph.app.utils.ResourceArgumentException
import com.photophonograph.app.utils.ResourceIOException
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlinx.coroutines.delay

internal class TransferSocket : Closeable {
    private val lock = Any()
    private var listener: ServerSocket? = null
    private var socket: Socket? = null
    private var closed = false

    suspend fun open(info: WifiP2pInfo, groupInterface: String?): Socket {
        if (info.isGroupOwner) {
            val localAddress = groupInterface?.let(NetworkInterface::getByName)
                ?.inetAddresses?.toList()?.firstOrNull { it is Inet4Address }
                ?: throw ResourceIOException(R.string.wifi_direct_address_unavailable)
            val server = synchronized(lock) {
                check(!closed)
                ServerSocket().also { listener = it }
            }
            server.use {
                it.reuseAddress = true
                it.soTimeout = 30_000
                it.bind(InetSocketAddress(localAddress, PORT))
                val accepted = it.accept()
                synchronized(lock) {
                    if (closed) {
                        accepted.close()
                        throw ResourceIOException(R.string.connection_cancelled)
                    }
                    socket = accepted
                }
                return accepted
            }
        }
        val address = InetSocketAddress(info.groupOwnerAddress, PORT)
        repeat(15) {
            val client = synchronized(lock) {
                check(!closed)
                Socket().also { socket = it }
            }
            try {
                client.connect(address, 1200)
                return client
            } catch (error: IOException) {
                client.close()
                delay(400)
            }
        }
        throw ResourceIOException(R.string.connect_transfer_service_failed)
    }

    override fun close() = synchronized(lock) {
        closed = true
        runCatching { listener?.close() }
        runCatching { socket?.close() }
        Unit
    }

    private companion object {
        const val PORT = 39247
    }
}

internal object PhotoWire {
    private const val MAGIC = 0x5050484f

    fun handshake(input: DataInputStream, output: DataOutputStream, sending: Boolean) {
        output.writeInt(MAGIC)
        output.writeInt(ShareInvite.VERSION)
        output.writeBoolean(sending)
        output.flush()
        checkTransfer(input.readInt() == MAGIC && input.readInt() == ShareInvite.VERSION, R.string.incompatible_share_protocol)
        checkTransfer(input.readBoolean() != sending, R.string.open_receive_on_one_device)
    }

    fun send(file: File, output: DataOutputStream) {
        val length = file.length()
        require(length in 1..MAX_PHOTO_BYTES)
        output.writeLong(length)
        val digest = file.inputStream().buffered().use { copy(it, output, length) }
        output.write(digest)
        output.flush()
    }

    fun receive(input: DataInputStream, file: File, remaining: Long): Long {
        val length = input.readLong()
        checkTransfer(length in 1..minOf(remaining, MAX_PHOTO_BYTES), R.string.invalid_received_photo_size)
        val digest = file.outputStream().buffered().use { copy(input, it, length) }
        val expected = ByteArray(32)
        input.readFully(expected)
        checkTransfer(MessageDigest.isEqual(digest, expected), R.string.photo_checksum_failed)
        return length
    }

    private fun checkTransfer(valid: Boolean, @androidx.annotation.StringRes messageRes: Int) {
        if (!valid) throw ResourceArgumentException(messageRes)
    }

    private fun copy(source: InputStream, destination: OutputStream, length: Long): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Photo stream ended before its declared length")
            destination.write(buffer, 0, count)
            hash.update(buffer, 0, count)
            remaining -= count
        }
        return hash.digest()
    }
}
