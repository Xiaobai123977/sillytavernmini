package com.stmini.core.engine.expression

import com.stmini.core.model.AudioChannelKind
import com.stmini.core.model.AudioChannelState
import com.stmini.core.model.AudioPlayerState
import com.stmini.core.model.AudioRepeatMode
import com.stmini.core.model.AudioTrackItem
import com.stmini.core.model.CharacterSpriteBinding
import com.stmini.core.model.ExpressionCatalog
import com.stmini.core.model.ExpressionConfig
import com.stmini.core.model.ExpressionDisplayMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch9ExpressionClassifierTest {
    private val standard = ExpressionCatalog.standardEmotions.toSet()

    @Test
    fun `explicit emotion tags beat keyword scoring and support english chinese macro and angle`() {
        assertEquals("joy", ExpressionClassifier.detectEmotion("我好难过 [emotion:joy] 别看我哭", standard))
        assertEquals("joy", ExpressionClassifier.detectEmotion("[EMOTION:Happy] 今天", standard))
        assertEquals("anger", ExpressionClassifier.detectEmotion("[表情:生气] 你太过分了", standard))
        assertEquals("love", ExpressionClassifier.detectEmotion("<emotion>喜欢</emotion> 其实才没有", standard))
        assertEquals("sadness", ExpressionClassifier.detectEmotion("{{emotion::悲伤}} 风平浪静", standard))
        assertEquals("embarrassment", ExpressionClassifier.detectEmotion("[emotion:害羞] 别盯着看", standard))
    }

    @Test
    fun `explicit custom tag resolves custom available emotion and falls back cleanly when unavailable`() {
        val avail = setOf("neutral", "wink", "joy")
        assertEquals("wink", ExpressionClassifier.detectEmotion("[emotion:wink] 眨眼", avail))
        // Tagging an emotion not in availableEmotions falls through to available sprite resolution.
        assertEquals("joy", ExpressionClassifier.detectEmotion("[emotion:anger] 好开心 微笑", avail))
    }

    @Test
    fun `chinese and english keyword scoring detects emotions`() {
        assertEquals("anger", ExpressionClassifier.detectEmotion("她愤怒地握紧拳头，厉声喝道：走开！", standard))
        assertEquals("sadness", ExpressionClassifier.detectEmotion("眼泪顺着脸颊滑落，她低声哭了起来，非常难过。", standard))
        assertEquals("surprise", ExpressionClassifier.detectEmotion("He gasped, shocked by the astonishing surprise.", standard))
        assertEquals("embarrassment", ExpressionClassifier.detectEmotion("她脸颊泛红，害羞地低下了头，满脸 blush。", standard))
        assertEquals("excitement", ExpressionClassifier.detectEmotion("太让人兴奋了！我迫不及待想要出发！", standard))
    }

    @Test
    fun `think blocks and unclosed think tails are ignored`() {
        assertEquals("joy", ExpressionClassifier.detectEmotion("<think>用户一定很悲伤难过哭泣</think> 今天真开心，微笑。", standard))
        assertEquals("neutral", ExpressionClassifier.detectEmotion("<think>我好生气 愤怒 怒吼", standard))
        assertEquals("sadness", ExpressionClassifier.detectEmotion("[emotion:sadness] <think>内部愤怒</think> 平静日常描写", standard))
    }

    @Test
    fun `fallback respects available emotions character isolation contract and defaults`() {
        val avail = setOf("joy", "wink")
        assertEquals("joy", ExpressionClassifier.detectEmotion("平平静静的陈述。", avail, fallback = "joy"))
        assertEquals("joy", ExpressionClassifier.detectEmotion("平平静静的陈述。", avail, fallback = "anger"))
        assertEquals("sadness", ExpressionClassifier.detectEmotion("无情绪文本", emptySet(), fallback = "sadness"))
        assertEquals("neutral", ExpressionClassifier.detectEmotion("", emptySet()))
    }

    @Test
    fun `expression config codec roundtrip preserves custom sprites and survives malformed input`() {
        val original = ExpressionConfig(
            displayMode = ExpressionDisplayMode.VISUAL_NOVEL,
            defaultEmotion = "joy",
            autoDetectFromReply = false,
            spriteHeightDp = 280,
            spritesByCharacter = mapOf(
                "char-1" to mapOf(
                    "neutral" to CharacterSpriteBinding("char-1", "neutral", "char_sprite:1", "a.png", 100L),
                    "wink" to CharacterSpriteBinding("char-1", "wink", "char_sprite:2", "wink.png", 200L),
                ),
            ),
        )
        val decoded = ExpressionConfigCodec.decode(ExpressionConfigCodec.encode(original))
        assertEquals(original, decoded)
        assertEquals(ExpressionConfig(), ExpressionConfigCodec.decode("not-json"))
        assertTrue(ExpressionConfigCodec.decode("""{"displayMode":"BOGUS"}""").displayMode == ExpressionDisplayMode.FLOATING)
    }

    @Test
    fun `audio track and player state codec roundtrip`() {
        val tracks = listOf(
            AudioTrackItem("t1", "晴夜", "https://example.com/a.mp3", channel = AudioChannelKind.BGM),
            AudioTrackItem("t2", "雨声", "blob:audio_track:2", blobKey = "audio_track:2", channel = AudioChannelKind.AMBIENT),
        )
        assertEquals(tracks, AudioTrackCodec.decode(AudioTrackCodec.encode(tracks)))
        val player = AudioPlayerState(
            bgm = AudioChannelState(AudioChannelKind.BGM, volume = 0.4f, repeatMode = AudioRepeatMode.SHUFFLE, currentIndex = 0, playlist = listOf(tracks[0])),
            ambient = AudioChannelState(AudioChannelKind.AMBIENT, muted = true, repeatMode = AudioRepeatMode.ONCE, playlist = listOf(tracks[1])),
        )
        val decoded = AudioTrackCodec.decodePlayerState(AudioTrackCodec.encodePlayerState(player))
        assertEquals(player.bgm.playlist, decoded.bgm.playlist)
        assertEquals(player.ambient.playlist, decoded.ambient.playlist)
        assertEquals(0.4f, decoded.bgm.volume)
        assertTrue(decoded.ambient.muted)
        assertFalse(decoded.bgm.playing)
        assertNotNull(decoded.bgm.currentTrack)
        assertNull(decoded.bgm.currentTrack?.takeIf { it.id != "t1" })
    }
}
