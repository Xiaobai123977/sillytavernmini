package com.stmini.core.model

interface ByteSource {
    suspend fun readAll(): ByteArray
}

interface ByteSink {
    suspend fun write(bytes: ByteArray)
}

class ByteArraySource private constructor(bytes: ByteArray) : ByteSource {
    private val content = bytes.copyOf()

    override suspend fun readAll(): ByteArray = content.copyOf()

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
