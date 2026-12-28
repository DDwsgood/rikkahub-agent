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
    fun `legacy qualifiers preserve full titles across languages and multi word CJK names`() {
        val landmark = MediaQuery("Eiffel Tower 地标").qualified()
        assertEquals("Eiffel Tower", landmark.subject)
        assertEquals("landmark", landmark.kind)
        assertEquals("地标", landmark.context)

        val rose = MediaQuery("Rosa 'Eiffel Tower' 月季").qualified()
        assertEquals("Rosa 'Eiffel Tower'", rose.subject)
        assertEquals("plant", rose.kind)
        assertEquals("月季", rose.context)

        val book = MediaQuery("The Little Prince 图书").qualified()
        assertEquals("The Little Prince", book.subject)
        assertEquals("book", book.kind)
        assertTrue(book.book)

        val timesSquare = MediaQuery("纽约 时代广场 地标").qualified()
        assertEquals("纽约 时代广场", timesSquare.subject)
        assertEquals("landmark", timesSquare.kind)

        val forbiddenCity = MediaQuery("北京 故宫 建筑").qualified()
        assertEquals("北京 故宫", forbiddenCity.subject)
        assertEquals("landmark", forbiddenCity.kind)

        val harryPotter = MediaQuery("哈利波特 魔法石 图书").qualified()
        assertEquals("哈利波特 魔法石", harryPotter.subject)
        assertEquals("book", harryPotter.kind)

        // Explicit context disambiguates without truncating a multi-word Chinese title.
        val fromContext = MediaQuery("纽约 时代广场", context = "地标").qualified()
        assertEquals("纽约 时代广场", fromContext.subject)
        assertEquals("landmark", fromContext.kind)

        // Legacy explicit context still appends the qualifier hints.
        val withContext = MediaQuery("Eiffel Tower 地标", context = "Paris").qualified()
        assertEquals("Eiffel Tower", withContext.subject)
        assertEquals("Paris 地标", withContext.context)
    }

    @Test
    fun `legacy qualifier parsing never truncates lowercase titles internal qualifiers or digit titles`() {
        for (raw in listOf("eiffel tower", "empire state building", "the rose",
            "中国 电影 博物馆", "北京 电影 学院", "上海 摄影 博物馆")) {
            val q = MediaQuery(raw).qualified()
            assertEquals(raw, "auto", q.kind)
            assertEquals(raw, "", q.canonical)
            assertEquals(raw, "", q.context)
            assertEquals(raw, raw, q.subject)
        }
        val art = MediaQuery("北京 798 艺术区 地标").qualified()
        assertEquals("landmark", art.kind)
        assertEquals("北京 798 艺术区", art.subject)
        assertEquals("地标", art.context)

        val memorial = MediaQuery("纽约 9/11 纪念馆 地标").qualified()
        assertEquals("landmark", memorial.kind)
        assertEquals("纽约 9/11 纪念馆", memorial.subject)

        val explicitEnglish = MediaQuery("Eiffel Tower landmark").qualified()
        assertEquals("landmark", explicitEnglish.kind)
        assertEquals("Eiffel Tower", explicitEnglish.subject)
        assertEquals("landmark", explicitEnglish.context)
    }

    @Test
    fun `Wikidata parenthetical labels match without match text helper`() {
        val rows = Json.parseToJsonElement("""[
          {"id":"Q1","label":"Eiffel Tower (Paris)","description":"tower in Paris, France"},
          {"id":"Q2","label":"Rosa 'Eiffel Tower' (cultivar)","description":"rose cultivar"}
        ]""").jsonArray.map { it.jsonObject }
        assertEquals("Q1", matchWikidata(rows, "Eiffel Tower", MediaQuery("Eiffel Tower", kind = "landmark")))
        assertEquals("Q2", matchWikidata(rows, "Rosa 'Eiffel Tower'", MediaQuery("Rosa 'Eiffel Tower'", kind = "plant")))
    }

    @Test
    fun `entity matching accepts common occupations products and landmarks`() {
        assertTrue(matchesEntity("person", "American actor and film producer"))
        assertTrue(matchesEntity("person", "French emperor and military leader"))
        assertTrue(matchesEntity("person", "film director"))
        assertTrue(matchesEntity("product", "American multinational technology company"))
        listOf(
            "church building in Paris",
            "football stadium in London",
            "waterfall in Iceland",
            "island in Greece",
            "mosque in Istanbul",
            "Buddhist monastery",
            "lighthouse on the coast",
        ).forEach { assertTrue(it, matchesEntity("landmark", it)) }
        assertFalse(matchesEntity("person", "2021 film directed by Martin Bourboulon"))
        assertFalse(matchesEntity("landmark", "2021 film directed by Martin Bourboulon"))
        assertFalse(matchesEntity("landmark", "painting of the Eiffel Tower"))
        assertFalse(matchesEntity("plant", "tower located in Paris"))
        assertFalse(matchesEntity("landmark", "Foo, a disambiguation page"))
    }

    @Test
    fun `Wikidata matching normalizes titles keeps two char CJK context and rejects ambiguous ties`() {
        val rows = Json.parseToJsonElement("""[
          {"id":"Q1","label":"Eiffel Tower (Paris)","match":{"text":"Eiffel Tower"},"description":"tower in Paris, France"},
          {"id":"Q2","label":"Eiffel Tower","match":{"text":"Eiffel Tower"},"description":"tower in Tokyo, Japan"}
        ]""").jsonArray.map { it.jsonObject }
        val q = MediaQuery("Eiffel Tower", kind = "landmark", context = "法国")
        assertEquals("Q1", matchWikidata(rows, "Eiffel Tower", q))

        val ambiguous = Json.parseToJsonElement("""[
          {"id":"Q3","label":"Same","description":"French tower"},
          {"id":"Q4","label":"Same","description":"French actor"}
        ]""").jsonArray.map { it.jsonObject }
        assertNull(matchWikidata(ambiguous, "Same", MediaQuery("Same", context = "法国")))

        val localized = Json.parseToJsonElement("""[
          {"id":"Q5","label":"月季","description":"月季 cultivar"}
        ]""").jsonArray.map { it.jsonObject }
        assertEquals("Q5", matchWikidata(localized, "月季", MediaQuery("月季", kind = "plant", context = "月季")))

        val fuzzy = Json.parseToJsonElement("""[
          {"id":"Q6","label":"Eiffel Tower","description":"tower in Paris"}
        ]""").jsonArray.map { it.jsonObject }
        assertEquals("Q6", matchWikidata(fuzzy, "Eiffel Tower landmark", MediaQuery("Eiffel Tower landmark", kind = "landmark")))
    }

    @Test
    fun `direct display urls allow legacy http but keep private address boundary`() {
        assertEquals("http://example.org/photo.jpg", directImageUrl("http://example.org/photo.jpg"))
        assertEquals("https://example.org/photo.jpg", directImageUrl("https://example.org/photo.jpg"))
        listOf("file:///tmp/test", "javascript:alert(1)", "https://127.0.0.1", "https://[::1]",
            "http://localhost", "http://192.168.0.1", "https://user:pass@example.org", "https://example.org/" + "a".repeat(5000)
        ).forEach { assertNull(it, directImageUrl(it)) }
        // Search/media candidates remain HTTPS-only.
        assertNull(publicImageUrl("http://example.org/photo.jpg"))
    }

    @Test
    fun `cache write failure is reported without throwing and oversized cache is rejected`() {
        val dir = java.nio.file.Files.createTempDirectory("media-cache-test").toFile()
        try {
            val file = java.io.File(dir, "image-cache")
            val data = byteArrayOf(1, 2, 3, 4)
            assertTrue(MediaQueryResolver.writeCacheFile(file, data))
            assertArrayEquals(data, MediaQueryResolver.readCacheFile(file))
            assertNull(MediaQueryResolver.readCacheFile(file, maxBytes = 2))

            // Writing over an existing directory must fail gracefully (models read-only/full disk).
            val blocked = java.io.File(dir, "blocked").apply { mkdirs() }
            java.io.File(blocked, "child").writeText("x")
            assertFalse(MediaQueryResolver.writeCacheFile(blocked, data))
            assertEquals(4, file.length().toInt())
        } finally {
            dir.deleteRecursively()
        }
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
