package com.stmini.core.model

interface ByteSource {
    suspend fun readAll(): ByteArray
}

interface ByteSink {
    suspend fun write(bytes: ByteArray)
}

class ByteArraySource(bytes: ByteArray) : ByteSource {
    private val content = bytes.copyOf()
    override suspend fun readAll(): ByteArray = content.copyOf()
}

class InMemoryByteSink : ByteSink {
    private var content = byteArrayOf()
    override suspend fun write(bytes: ByteArray) { content = bytes.copyOf() }
    fun snapshot(): ByteArray = content.copyOf()
}
