package io.pinco.poc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

internal const val HEADER_SIZE = 8
internal const val MAX_VALUE_SIZE = 512
internal const val MAX_MESSAGE_SIZE = 4096
internal const val ASSEMBLY_TIMEOUT_MS = 5_000L

internal class OutboundMessage(
    private val bytes: ByteArray,
    private val id: Int,
    valueSize: Int,
) {
    init {
        require(bytes.size in 1..MAX_MESSAGE_SIZE && id in 0..0xffff)
        require(valueSize in (HEADER_SIZE + 1)..MAX_VALUE_SIZE)
    }

    private val chunkSize = valueSize - HEADER_SIZE
    private val count = (bytes.size + chunkSize - 1) / chunkSize
    private var index = 0

    val finished: Boolean get() = index == count

    fun nextFrame(): ByteArray {
        val offset = index * chunkSize
        val length = minOf(chunkSize, bytes.size - offset)
        return ByteBuffer.allocate(HEADER_SIZE + length)
            .put(1)
            .put(0)
            .putShort(id.toShort())
            .putShort((index++).toShort())
            .putShort(count.toShort())
            .put(bytes, offset, length)
            .array()
    }
}

internal class InboundMessage {
    private val bytes = ByteArrayOutputStream()
    private var id = -1
    private var count = 0
    private var nextIndex = 0
    private var lastAcceptedAtMs: Long? = null

    fun accept(frame: ByteArray, nowMs: Long): ByteArray? {
        val lastAccepted = lastAcceptedAtMs
        require(lastAccepted == null || nowMs - lastAccepted < ASSEMBLY_TIMEOUT_MS)
        require(frame.size in (HEADER_SIZE + 1)..MAX_VALUE_SIZE)
        val header = ByteBuffer.wrap(frame)
        require(header.get().toInt() == 1 && header.get().toInt() == 0)
        val messageId = header.short.toInt() and 0xffff
        val index = header.short.toInt() and 0xffff
        val total = header.short.toInt() and 0xffff
        require(total in 1..MAX_MESSAGE_SIZE && index < total && index == nextIndex)
        if (index == 0) {
            id = messageId
            count = total
        }
        require(id == messageId && count == total)
        val length = frame.size - HEADER_SIZE
        require(bytes.size() + length <= MAX_MESSAGE_SIZE)
        bytes.write(frame, HEADER_SIZE, length)
        nextIndex++
        lastAcceptedAtMs = nowMs
        return if (nextIndex == count) bytes.toByteArray() else null
    }
}
