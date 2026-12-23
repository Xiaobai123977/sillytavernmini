package com.stmini.core.storage.media

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

class MediaHeaderProbeTest {
    private fun png(w:Int,h:Int)=ByteArray(24).also { byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,13,10,26,10).copyInto(it); it[12]=0x49; it[13]=0x48; it[14]=0x44; it[15]=0x52; for(i in 0..3) { it[16+i]=(w ushr (24-i*8)).toByte(); it[20+i]=(h ushr (24-i*8)).toByte() } }
    private fun webp(kind:String,w:Int=17,h:Int=23):ByteArray { val b=ByteArray(30); "RIFF".toByteArray().copyInto(b); "WEBP".toByteArray().copyInto(b,8); kind.toByteArray().copyInto(b,12); when(kind) { "VP8 " -> {b[23]=0x9d.toByte();b[24]=1;b[25]=0x2a;b[26]=w.toByte();b[28]=h.toByte()}; "VP8L" -> {b[20]=0x2f;val bits=(w-1) or ((h-1) shl 14);for(i in 0..3)b[21+i]=(bits ushr (8*i)).toByte()}; else -> {val ww=w-1;val hh=h-1;b[24]=ww.toByte();b[25]=(ww ushr 8).toByte();b[27]=hh.toByte();b[28]=(hh ushr 8).toByte()} }; return b }
    @Test fun readsPngGifAllWebpAndJpegHeaders() {
        assertEquals(17,MediaHeaderProbe.imageDimensions(png(17,31))?.width)
        val gif=ByteArray(10); "GIF89a".toByteArray().copyInto(gif); gif[6]=9;gif[8]=11;assertEquals(11,MediaHeaderProbe.imageDimensions(gif)?.height)
        assertEquals(17,MediaHeaderProbe.imageDimensions(webp("VP8 "))?.width,"VP8 lossy")
        assertEquals(17,MediaHeaderProbe.imageDimensions(webp("VP8L"))?.width,"VP8 lossless")
        assertEquals(17,MediaHeaderProbe.imageDimensions(webp("VP8X"))?.width,"VP8 extended")
        val jpeg=byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte(),0xc0.toByte(),0,8,8,0,31,0,17,1,0xff.toByte(),0xda.toByte())
        assertEquals(17,MediaHeaderProbe.imageDimensions(jpeg)?.width)
    }
    @Test fun rejectsTruncatedAndInvalidDimensionsAndChecksPdfBound() {
        assertNull(MediaHeaderProbe.imageDimensions(byteArrayOf(0x89.toByte(),0x50,0x4e,0x47)))
        assertNull(MediaHeaderProbe.imageDimensions(ByteArray(24).also { it[0]=0x89.toByte();it[1]=0x50;it[2]=0x4e;it[3]=0x47 }))
        assertTrue(MediaHeaderProbe.isValidPdf(ByteArray(30).also { "%PDF-".toByteArray().copyInto(it,4) }))
        assertFalse(MediaHeaderProbe.isValidPdf(ByteArray(0)))
        assertFalse(MediaHeaderProbe.isValidPdf(ByteArray(MediaHeaderProbe.MAX_PDF_BYTES+1)))
    }
}
