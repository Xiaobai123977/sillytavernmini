package com.stmini.core.model

interface ByteSource {
    suspend fun readAll(): ByteArray
}

interface BoundedByteSource : ByteSource {
    /** Returns null when the source exceeds the limit, without buffering beyond it. */
    suspend fun readUpTo(maxBytes: Long): ByteArray?
}

interface ByteSink {
    suspend fun write(bytes: ByteArray)
}

class ByteArraySource private constructor(bytes: ByteArray) : BoundedByteSource {
    private val content = bytes.copyOf()

    override suspend fun readAll(): ByteArray = content.copyOf()

    override suspend fun readUpTo(maxBytes: Long): ByteArray? {
        require(maxBytes >= 0)
        return if (content.size.toLong() > maxBytes) null else content.copyOf()
    }

    override fun equals(other: Any?): Boolean = other is ByteArraySource && content.contentEquals(other.content)
    override fun hashCode(): Int = content.contentHashCode()
    override fun toString(): String = "ByteArraySource(size=${content.size})"

    companion object {
        fun of(bytes: ByteArray): ByteArraySource = ByteArraySource(bytes)
    }
}

class InMemoryByteSink private constructor() : ByteSink {
    private var content = byteArrayOf()
    override suspend fun write(bytes: ByteArray) { content = bytes.copyOf() }
    fun snapshot(): ByteArray = content.copyOf()

    companion object {
        fun create(): InMemoryByteSink = InMemoryByteSink()
    }
}
