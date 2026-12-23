package com.stmini.core.storage.media

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JvmImageSanitizerTest {
    private class Transcoder : ImagePlatformTranscoder {
        var calls=0; var valid=true; var qualities:List<Int>?=null
        override suspend fun isValidFirstFrame(sourceBytes:ByteArray)=valid
        override suspend fun decodeAndEncodeJpeg(sourceBytes:ByteArray,maxEdge:Int,maxOutputBytes:Int,qualities:List<Int>):SafeImageAttachment? { calls++;this.qualities=qualities;return SafeImageAttachment(byteArrayOf(1),"image/jpeg",1,1,true) }
    }
    private fun gif()=byteArrayOf(71,73,70,56,57,97,1,0,1,0)
    @Test fun keepsAnimatedOriginalWhenMagicDimensionsAndFrameAreValid()= runBlocking {
        val transcoder=Transcoder(); val sanitizer=JvmImageSanitizer(transcoder); val input=gif()
        val result=sanitizer.sanitize(ByteArraySource.of(input),"animated.gif") as DomainResult.Ok
        assertFalse(result.value.converted); assertEquals("image/gif",result.value.mimeType); assertArrayEquals(input,result.value.copyBytes()); assertEquals(0,transcoder.calls)
        val mismatchedExtension = sanitizer.sanitize(ByteArraySource.of(input),"wrong.png") as DomainResult.Ok; assertFalse(mismatchedExtension.value.converted); assertEquals(0,transcoder.calls)
        transcoder.valid=false; sanitizer.sanitize(ByteArraySource.of(input),"animated.gif"); assertEquals(1,transcoder.calls);assertEquals(listOf(90,75,55),transcoder.qualities)
    }
    @Test fun missingOrInvalidFirstFrameValidationNeverPassesThroughOriginal()= runBlocking {
        val input=gif()
        val defaultingTranscoder=object:ImagePlatformTranscoder {
            var calls=0
            override suspend fun decodeAndEncodeJpeg(sourceBytes:ByteArray,maxEdge:Int,maxOutputBytes:Int,qualities:List<Int>):SafeImageAttachment? { calls++;return null }
        }
        val defaultResult=JvmImageSanitizer(defaultingTranscoder).sanitize(ByteArraySource.of(input),"animated.gif")
        assertTrue(defaultResult is DomainResult.Err)
        assertEquals(1,defaultingTranscoder.calls)

        val rejectingTranscoder=object:ImagePlatformTranscoder {
            var calls=0
            override suspend fun isValidFirstFrame(sourceBytes:ByteArray)=false
            override suspend fun decodeAndEncodeJpeg(sourceBytes:ByteArray,maxEdge:Int,maxOutputBytes:Int,qualities:List<Int>):SafeImageAttachment? { calls++;return null }
        }
        val rejectedResult=JvmImageSanitizer(rejectingTranscoder).sanitize(ByteArraySource.of(input),"animated.gif")
        assertTrue(rejectedResult is DomainResult.Err)
        assertEquals(1,rejectingTranscoder.calls)
    }
    @Test fun boundedOversizeReturnsValidationWithoutTranscoding()= runBlocking {
        val transcoder=Transcoder(); val result=JvmImageSanitizer(transcoder).sanitize(ByteArraySource.of(ByteArray(JvmImageSanitizer.MAX_SOURCE_BYTES+1)),"x.png")
        assertTrue(result is DomainResult.Err);assertEquals("image_source_too_large",(result as DomainResult.Err).error.code);assertEquals(0,transcoder.calls)
    }
}
