package com.music.laya.data.lyrics

import com.music.laya.data.lyrics.HangulPronunciation.Language
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HangulPronunciationTest {

    private fun ja(original: String, romanized: String) =
        HangulPronunciation.fromRomanized(original, romanized, Language.Japanese)

    private fun zh(original: String, romanized: String) =
        HangulPronunciation.fromRomanized(original, romanized, Language.Chinese)

    @Test
    fun japaneseSyllables() {
        assertEquals("아이시테루", HangulPronunciation.romaji("aishiteru"))
        assertEquals("와타시", HangulPronunciation.romaji("watashi"))
        assertEquals("츠키", HangulPronunciation.romaji("tsuki"))
        assertEquals("데스", HangulPronunciation.romaji("desu"))
        assertEquals("후유", HangulPronunciation.romaji("fuyu"))
        assertEquals("쿄", HangulPronunciation.romaji("kyo"))
        assertEquals("샤신", HangulPronunciation.romaji("shashin"))
        assertEquals("쟈", HangulPronunciation.romaji("ja"))
        assertEquals("츄", HangulPronunciation.romaji("chu"))
        assertEquals("오", HangulPronunciation.romaji("wo"))
    }

    @Test
    fun syllabicNAndDoubledConsonants() {
        assertEquals("신지츠", HangulPronunciation.romaji("shinjitsu"))
        assertEquals("온나", HangulPronunciation.romaji("onna"))
        assertEquals("콘야", HangulPronunciation.romaji("kon'ya"))
        assertEquals("센파이", HangulPronunciation.romaji("sempai"))
        assertEquals("킷토", HangulPronunciation.romaji("kitto"))
        assertEquals("맛챠", HangulPronunciation.romaji("matcha"))
        assertEquals("밋츠", HangulPronunciation.romaji("mittsu"))
        assertEquals("응", HangulPronunciation.romaji("n"))
    }

    @Test
    fun longVowelsGetTheirOwnSyllable() {
        assertEquals("토오쿄오", HangulPronunciation.romaji("Tōkyō"))
        assertEquals("다이죠오부", HangulPronunciation.romaji("daijōbu"))
        assertEquals("류우", HangulPronunciation.romaji("ryū"))
    }

    @Test
    fun notRomajiIsLeftAlone() {
        assertNull(HangulPronunciation.romaji("the"))
        assertNull(HangulPronunciation.romaji("love"))
        assertNull(HangulPronunciation.romaji("x"))
    }

    @Test
    fun englishInTheOriginalLineStaysEnglish() {
        assertEquals("아이시테루 baby", ja("愛してる baby", "Aishiteru baby"))
        assertEquals("I love you, 즛토", ja("I love you, ずっと", "I love you, zutto"))
        // "no" is a particle here, not English: the original line has no Latin "no".
        assertEquals("키미 노 나마에", ja("君の名前", "kimi no namae"))
        assertEquals("Oh 유메 오 미타 oh", ja("Oh 夢を見た oh", "Oh yume o mita oh"))
    }

    @Test
    fun punctuationAndSpacingSurvive() {
        assertEquals("(아이타이)", ja("(会いたい)", "(aitai)"))
        assertEquals("하나비, 하나비!", ja("花火、花火!", "hanabi, hanabi!"))
    }

    @Test
    fun mandarinSyllables() {
        assertEquals("워아이니", HangulPronunciation.pinyin("wǒàinǐ"))
        assertEquals("워먼", HangulPronunciation.pinyin("wǒmen"))
        assertEquals("중궈", HangulPronunciation.pinyin("Zhōngguó"))
        assertEquals("셰셰", HangulPronunciation.pinyin("xièxiè"))
        assertEquals("펑유", HangulPronunciation.pinyin("péngyǒu"))
        assertEquals("시환", HangulPronunciation.pinyin("xǐhuān"))
        assertEquals("융위안", HangulPronunciation.pinyin("yǒngyuǎn"))
        assertEquals("자", HangulPronunciation.pinyin("jiā"))
        assertEquals("취", HangulPronunciation.pinyin("qù"))
        assertEquals("스", HangulPronunciation.pinyin("shì"))
        assertEquals("짜이", HangulPronunciation.pinyin("zài"))
        assertEquals("두이", HangulPronunciation.pinyin("duì"))
        assertEquals("웨이", HangulPronunciation.pinyin("wèi"))
        assertEquals("뉘", HangulPronunciation.pinyin("nǚ"))
        assertEquals("거런", HangulPronunciation.pinyin("gèrén"))
        assertEquals("시안", HangulPronunciation.pinyin("Xī'ān"))
        assertEquals("톈", HangulPronunciation.pinyin("tiān"))
        assertEquals("쥔", HangulPronunciation.pinyin("jūn"))
    }

    @Test
    fun chineseLineKeepsItsEnglish() {
        assertEquals("워 아이 니 my love", zh("我爱你 my love", "Wǒ ài nǐ my love"))
    }

    @Test
    fun scripts() {
        assertTrue(HangulPronunciation.needsHangul("夢"))
        assertTrue(HangulPronunciation.needsHangul("ゆめ"))
        assertFalse(HangulPronunciation.needsHangul("사랑해 baby"))
        assertTrue(HangulPronunciation.hasHangul("사랑해"))
        assertTrue(HangulPronunciation.hasOtherScript("люблю"))
        assertFalse(HangulPronunciation.hasOtherScript("love 사랑 夢"))
        assertEquals(Language.Japanese, HangulPronunciation.languageOf("ja"))
        assertEquals(Language.Chinese, HangulPronunciation.languageOf("zh-CN"))
        assertNull(HangulPronunciation.languageOf("ko"))
    }

    @Test
    fun wordsTheRulesCannotReadAreReported() {
        val unread = mutableListOf<String>()
        assertEquals(
            "키미 xyz baby",
            HangulPronunciation.fromRomanized("君 baby", "Kimi xyz baby", Language.Japanese, unread),
        )
        // "baby" is the original's own English, not something the rules missed.
        assertEquals(listOf("xyz"), unread)
    }
}
