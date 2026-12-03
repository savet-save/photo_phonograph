package com.photophonograph.app.ui.nearby

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

internal const val MAX_PHOTOS = 200
internal const val MAX_PHOTO_BYTES = 512L * 1024 * 1024
internal const val MAX_BATCH_BYTES = 4L * 1024 * 1024 * 1024

internal data class ShareInvite(val token: String, val name: String, val count: Int, val bytes: Long) {
    init {
        require(token.matches(Regex("[0-9a-f]{32}")))
        require(name.length in 1..80 && count in 1..MAX_PHOTOS && bytes in count.toLong()..MAX_BATCH_BYTES)
    }

    fun write(output: DataOutputStream) {
        output.writeUTF(token)
        output.writeUTF(name)
        output.writeInt(count)
        output.writeLong(bytes)
    }

    companion object {
        const val VERSION = 1

        fun newToken() = UUID.randomUUID().toString().replace("-", "")

        fun read(input: DataInputStream) =
            ShareInvite(input.readUTF(), input.readUTF(), input.readInt(), input.readLong())
    }
}
