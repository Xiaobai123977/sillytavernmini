package com.stmini.core.engine.regex

import com.stmini.core.model.RawJsonDocument
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RegexEngineTest {
    @Test fun readsRealSillyTavernCardFixture() {
        val path = Path.of("D:/STmini/docs_archive/test_cards/mvu_sample_card.json")
        if (!Files.exists(path)) return
        val scripts = RegexScriptParser.parseCard(RawJsonDocument.fromJsonString(Files.readString(path)))
        assertEquals(2, scripts.size)
        assertEquals("/<UpdateVariable>[\\s\\S]*?<\\/UpdateVariable>/gi", scripts[0].findRegex)
        assertTrue(scripts[0].markdownOnly)
        assertTrue(scripts[0].runOnEdit)
        assertEquals(setOf(2), scripts[0].placement)
        assertNull(scripts[0].minDepth)
    }

    @Test fun javascriptFlagsNamedGroupsAndMatchSubstitution() {
        val script = RegexScript(findRegex = "/(?<word>cat)/gi", replaceString = "{{match}}:$<word>", placement = setOf(2))
        assertEquals("cat:cat cat:cat", RegexEngine.run(script, "cat cat"))
        assertEquals("cat: cat", RegexEngine.run(script.copy(findRegex = "/cat/"), "cat cat"))
        assertEquals("cat cat", RegexEngine.run(script.copy(findRegex = "/cat/", replaceString = "{{char}}"), "cat cat", macroSubstitution = { if (it == "{{char}}") "cat" else it }))
        assertNull(RegexEngine.compile("/[a-/z"))
        assertTrue(RegexEngine.compile("/a.b/is")!!.containsMatchIn("A\nb"))
    }

    @Test fun escapedMacroSubstitutionOnlyEscapesMacroValues() {
        val script = RegexScript(
            findRegex = "/^\\d+{{user}}-(.*?)-{{char}}$/",
            replaceString = "matched",
            substituteRegex = RegexSubstitution.ESCAPED.value,
        )
        val substitute = { value: String ->
            when (value) {
                "{{user}}" -> "a.b"
                "{{char}}" -> "x+y"
                else -> value
            }
        }
        assertEquals("matched", RegexEngine.run(script, "123a.b-middle-x+y", substitute))
    }
    @Test fun trimAndModeDepthFiltering() {
        val script = RegexScript(findRegex = "/(x)/g", replaceString = "[$1]", trimStrings = listOf("x"), placement = setOf(2), promptOnly = true, minDepth = 2)
        assertEquals("[]", RegexEngine.apply(listOf(script), "x", RegexApplyOptions(RegexPlacement.AI_OUTPUT, isPrompt = true, depth = 2)))
        assertEquals("x", RegexEngine.apply(listOf(script), "x", RegexApplyOptions(RegexPlacement.AI_OUTPUT, isPrompt = true, depth = 1)))
    }

    @Test fun cardJsonHonorsGlobalAndScopedFields() {
        val doc = RawJsonDocument.fromJsonString("""{"regex":[{"findRegex":"/a/g","replaceString":"b","placement":[1],"disabled":true}],"data":{"extensions":{"regex_scripts":[{"findRegex":"/x/i","replaceString":"y","placement":[5],"substituteRegex":2,"minDepth":-1,"maxDepth":4}]}}}""")
        assertTrue(RegexScriptParser.parseGlobal(doc).single().disabled)
        val card = RegexScriptParser.parseCard(doc).single()
        assertEquals(2, card.substituteRegex)
        assertEquals(-1, card.minDepth)
        assertEquals(4, card.maxDepth)
    }
}
