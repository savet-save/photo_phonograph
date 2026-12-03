package com.photophonograph.app.ui.nearby

import android.net.wifi.p2p.WifiP2pInfo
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
                ?: throw IOException("无法获取 Wi-Fi Direct 组的本机地址")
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
                        throw IOException("连接已取消")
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
        throw IOException("无法连接对方的传输服务")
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
        require(input.readInt() == MAGIC && input.readInt() == ShareInvite.VERSION) { "对方的分享协议不兼容" }
        require(input.readBoolean() != sending) { "请在一台设备上打开接收照片" }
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
        require(length in 1..minOf(remaining, MAX_PHOTO_BYTES)) { "收到的照片大小无效" }
        val digest = file.outputStream().buffered().use { copy(input, it, length) }
        val expected = ByteArray(32)
        input.readFully(expected)
        require(MessageDigest.isEqual(digest, expected)) { "照片校验失败" }
        return length
    }

    private fun copy(source: InputStream, destination: OutputStream, length: Long): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("照片传输中断")
            destination.write(buffer, 0, count)
            hash.update(buffer, 0, count)
            remaining -= count
        }
        return hash.digest()
    }
}
