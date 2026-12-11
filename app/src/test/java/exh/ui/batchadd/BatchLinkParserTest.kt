package exh.ui.batchadd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BatchLinkParserTest {
    @Test
    fun `links are extracted in encounter order and normalized duplicates are ignored`() {
        val links = BatchLinkParser.parse(
            """
                First: https://source.example/manga/one.
                [Second](https://source.example/manga/two)
                Again https://source.example/manga/one/
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                "https://source.example/manga/one",
                "https://source.example/manga/two",
            ),
            links,
        )
    }

    @Test
    fun `visited e hentai links use the selected host`() {
        assertEquals(
            listOf("https://exhentai.org/g/123456/abcdef"),
            BatchLinkParser.parse("123456.abcdef:", useExhentai = true),
        )
    }
}
