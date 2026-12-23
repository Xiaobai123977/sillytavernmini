package com.stmini.core.model

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Phase4MediaModelsTest {
    @Test fun llmMessageKeepsDataClassApiAndFreezesAttachments() {
        val part=LlmAttachmentPart.ofInline(AttachmentKind.IMAGE,"image/png","x.png","eA==","fallback")
        val mutable= mutableListOf(part)
        val msg=LlmMessage("user","hello","n",mutable)
        mutable.clear()
        val (role,content,name,attachments)=msg
        assertEquals("user",role); assertEquals("hello",content); assertEquals("n",name); assertEquals(listOf(part),attachments)
        val copySource= mutableListOf(part)
        val copy=msg.copy(attachments=copySource); copySource.clear()
        assertEquals(1,copy.attachments.size)
        assertEquals(msg,copy); assertEquals(msg.hashCode(),copy.hashCode())
        assertEquals("LlmMessage(role=user, content=hello, name=n, attachments=[$part])",msg.toString())
        assertNotEquals(msg,msg.copy(content="different"))
    }
    @Test fun byteAndMediaValuesDefensivelyCopy() {
        val source=byteArrayOf(1,2,3); val pending=PendingUserAttachment.of(AttachmentKind.IMAGE,"image/png","x.png",source)
        source[0]=9; val copied=pending.copyBytes()!!; assertEquals(1,copied[0].toInt()); copied[1]=8; assertEquals(2,pending.copyBytes()!![1].toInt())
        val image=SafeImageAttachment(source,"image/png",1,1,false); source[0]=7; val imageBytes=image.copyBytes(); imageBytes[0]=0; assertEquals(9,image.copyBytes()[0].toInt())
        val audioInput=byteArrayOf(4,5); val audio=SpeechAudioPayload(audioInput,"mp3","audio/mpeg"); audioInput[0]=0; assertEquals(4,audio.copyBytes()[0].toInt())
        assertEquals(2L,audio.sizeBytes)
    }
    @Test fun byteArrayBoundedReadCopiesAndRejectsNegativeLimit() = runBlocking {
        val source=ByteArraySource.of(byteArrayOf(1,2,3))
        assertArrayEquals(byteArrayOf(1,2,3),source.readUpTo(3))
        assertNull(source.readUpTo(2))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { source.readUpTo(-1) } }
    }
    @Test fun speechConfigValidatesEndpointAndClampsSpeed() {
        assertEquals(4.0,SpeechConfig.of(speed=99.0).speed)
        assertEquals(.25,SpeechConfig.of(speed=0.0).speed)
        assertThrows(IllegalArgumentException::class.java) { SpeechConfig.of(baseUrl="ftp://example.com") }
        assertThrows(IllegalArgumentException::class.java) { SpeechConfig.of(baseUrl="https://user@example.com") }
        assertThrows(IllegalArgumentException::class.java) { SpeechConfig.of(baseUrl="https://example.com/?x=1") }
        assertTrue(SpeechConfig.of().ready)
        val endpoint=SpeechConfig.of(engine=TtsEngineKind.OPENAI_COMPATIBLE,baseUrl="https://voice.example")
        assertTrue(endpoint.apiReady); assertTrue(endpoint.ready); assertFalse(endpoint.hasApiKey)
    }
}
