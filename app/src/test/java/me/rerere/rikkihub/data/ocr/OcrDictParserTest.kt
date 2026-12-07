package me.rerere.rikkihub.data.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OcrDictParserTest {
    @Test
    fun parsesQuotedEscapedAndSpaceCharactersAndAppendsTrailingSpace() {
        val yaml = """
            Global:
              model_name: PP-OCRv6_small_rec
            PreProcess:
              transform_ops:
              - DecodeImage:
                  img_mode: BGR
            PostProcess:
              name: CTCLabelDecode
              # dictionary entries
              character_dict:
              - '!'
              - '"'
              - ''''
              - ' '
              - "\""
              - "\\"
              - "\t"
              - "\\n"
              - a
              - 中
              - あ
              other_section: ignored
            TrailingSection:
              key: value
        """.trimIndent()

        val parsed = OcrDictParser.parse(yaml)

        assertEquals(
            listOf("!", "\"", "'", " ", "\"", "\\", "\t", "\\n", "a", "中", "あ", " "),
            parsed,
        )
    }

    @Test
    fun doesNotDuplicateTrailingSpaceWhenAlreadyPresent() {
        val yaml = """
            PostProcess:
              character_dict:
              - a
              - b
              - ' '
        """.trimIndent()

        assertEquals(listOf("a", "b", " "), OcrDictParser.parse(yaml))
    }

    @Test
    fun handlesCrlfLineEndingsAndIndentedListItems() {
        val yaml = "PostProcess:\r\n  character_dict:\r\n    - 'x'\r\n    - 'y'\r\n"

        assertEquals(listOf("x", "y", " "), OcrDictParser.parse(yaml))
    }

    @Test
    fun throwsWhenPostProcessSectionMissing() {
        val yaml = """
            PreProcess:
              character_dict:
              - a
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) {
            OcrDictParser.parse(yaml)
        }
    }

    @Test
    fun throwsWhenCharacterDictMissingUnderPostProcess() {
        val yaml = """
            PostProcess:
              name: CTCLabelDecode
            Other:
              character_dict:
              - a
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) {
            OcrDictParser.parse(yaml)
        }
    }

    @Test
    fun throwsWhenCharacterDictIsEmpty() {
        val yaml = """
            PostProcess:
              character_dict:
              next_key: 1
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) {
            OcrDictParser.parse(yaml)
        }
    }
}
