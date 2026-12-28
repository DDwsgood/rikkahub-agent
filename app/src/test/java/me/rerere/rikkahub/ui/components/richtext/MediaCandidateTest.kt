package me.rerere.rikkahub.ui.components.richtext

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class MediaCandidateTest {
    @Test
    fun `same name routes by intent, alias, canonical name and film year`() {
        val tower = MediaQuery("埃菲尔铁塔")
        val rose = tower.copy(kind = "plant", canonical = "Rosa 'Eiffel Tower'")
        val film = tower.copy(kind = "film", context = "2021 法国")
        val book = tower.copy(kind = "book", canonical = "9787300087641")
        assertEquals("zh", tower.lang)
        assertEquals("en", rose.lang)
        assertTrue(book.book)
        assertFalse(tower.book)
        assertFalse(MediaQuery("Eiffel Tower").book)
        for ((hint, kind) in listOf("巴黎 地标" to "landmark", "蔷薇属 月季品种" to "plant",
            "罗兰·巴特 图书" to "book", "2021年 法国 电影" to "film")) {
            val q = MediaQuery("埃菲尔铁塔 $hint").qualified()
            assertEquals("埃菲尔铁塔", q.subject)
            assertEquals(kind, q.kind)
            if (kind == "film") assertEquals("2021", q.year)
        }
        assertEquals(4, listOf(tower, rose, film, book).distinctBy { it.key }.size)
        val rows = Json.parseToJsonElement("""[
          {"id":"Q243","label":"Eiffel Tower","match":{"text":"埃菲尔铁塔"},"description":"tower located on the Champ de Mars in Paris, France"},
          {"id":"Q97164958","label":"Eiffel","match":{"text":"埃菲尔铁塔"},"description":"2021 film directed by Martin Bourboulon"},
          {"id":"Q83667184","label":"Rosa 'Eiffel Tower'","description":"rose cultivar"}
        ]""").jsonArray.map { it.jsonObject }
        assertEquals("Q243", matchWikidata(rows, tower.subject, tower.copy(kind = "landmark")))
        assertEquals("Q97164958", matchWikidata(rows, film.subject, film))
        assertNull(matchWikidata(rows, film.subject, film.copy(context = "1980")))
        assertEquals("Q83667184", matchWikidata(rows, rose.subject, rose))
        assertNull(matchWikidata(rows, tower.subject, rose))
        assertFalse(matchesEntity("landmark", "painting of the Eiffel Tower"))
        assertFalse(matchesEntity("plant", "tower located in Paris"))
    }

    @Test
    fun `Commons keeps source and dimensions, filters logos, and ranks within the right subject`() {
        assertTrue(matchesMediaCategory("Rosa 'Eiffel Tower'", "Eiffel Tower Rose.jpg"))
        assertFalse(matchesMediaCategory("Rosa 'Eiffel Tower'", "Flower show 2024 (23).jpg"))
        assertFalse(matchesMediaCategory("Eiffel Tower", "Album de Paris 1900.jpg"))
        fun page(name: String, mime: String = "image/jpeg", license: String = "CC BY 2.0") = """
            {"title":"File:$name","imageinfo":[{"mime":"$mime","width":1366,"height":2048,
              "descriptionurl":"https://commons.wikimedia.org/wiki/File:$name","thumburl":"https://upload.wikimedia.org/$name",
              "extmetadata":{"Artist":{"value":"<b>Photographer</b>"},"LicenseShortName":{"value":"$license"}}}]}
        """
        val pages = listOf(page("Rose.jpg"), page("Logo.png"), page("Drawing.svg", "image/svg+xml"), page("Poster.jpg", license = "Fair use"))
        val response = Json.parseToJsonElement("""{"query":{"pages":[${pages.joinToString()}]}}""").jsonObject
        val rose = parseCommons(response, "Q83667184").single()
        assertEquals("Photographer", rose.author)
        assertEquals(1366, rose.originalWidth)
        assertEquals("portrait", rose.toolItem().string("orientation"))
        val wide = rose.copy(url = "https://upload.wikimedia.org/wide.jpg", width = 1600, height = 900)
        val other = MediaCandidate("https://example.org/page.jpg", width = 1600, height = 900)
        assertEquals(listOf(wide, rose, other), rankMedia(listOf(other, rose, wide, rose), "16:9"))
        assertEquals(rose, rankMedia(listOf(wide, rose), "2:3").first())
    }

    @Test
    fun `media references come only from matching search tool results`() {
        val image = MediaCandidate("https://example.org/photo.jpg", width = 960, height = 1440)
        val json = buildJsonObject { put("kind", "image"); put("items", JsonArray(listOf(image.toolItem()))) }.toString()
        val tool = UIMessagePart.Tool("1", "search_media", "{}", listOf(UIMessagePart.Text(json)))
        assertEquals(image, mediaReferences(listOf(tool))[image.ref])
        assertTrue(mediaReferences(listOf(tool.copy(toolName = "other"), UIMessagePart.Text(json))).isEmpty())
        assertTrue(mediaReferences(listOf(tool.copy(output = listOf(UIMessagePart.Text(json.replace(image.ref, "bad")))))).isEmpty())
        assertTrue(mediaReferences(emptyList()).isEmpty())
    }

    @Test
    fun `private addresses and offline misses never become downloads`() = runBlocking {
        listOf("file:///tmp/test", "http://example.org", "https://127.0.0.1", "https://[::1]",
            "https://localhost", "https://192.168.0.1", "https://user:pass@example.org").forEach { assertNull(publicImageUrl(it)) }
        assertTrue(MediaQueryResolver.candidates(null, MediaQuery("埃菲尔铁塔"), false).isEmpty())
        assertNull(MediaQueryResolver.load(null, MediaCandidate("https://example.org/photo.jpg"), false))
    }
}
