package mihon.feature.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

class TitleShareTest {
    private val manga = Manga.create().copy(
        id = 7,
        source = 2499283573021220255L,
        url = "/title/abc",
        title = "One Piece",
        thumbnailUrl = "https://cdn.example/op.jpg",
    )
    private val mangaDex = TitleShare.source(manga.source, "MangaDex", "en", "eu.kanade.ext.mangadex", manga.url)

    @Test
    fun `the source carries id, name, language, package and the title URL`() {
        assertEquals(SocialSource(manga.source, "MangaDex", "en", "eu.kanade.ext.mangadex", "/title/abc"), mangaDex)
        // A title URL that may not be shared (not a path or public https) is left out; the source still goes.
        assertNull(TitleShare.source(1L, "Src", "en", null, "javascript:alert(1)")?.url)
        // Long names and languages are cut to what the backend accepts.
        val long = checkNotNull(TitleShare.source(1L, "n".repeat(99), "l".repeat(20), null, "/x"))
        assertEquals(80, long.name.length)
        assertEquals(12, long.lang.length)
        // Local and stub sources share nothing.
        assertNull(TitleShare.source(0L, "Local", "other", null, "/x"))
    }

    @Test
    fun `content is the explicit projection with the source, the cover only when covers are shared`() {
        val base = checkNotNull(SocialIdentity.content(manga))
        val withCover = checkNotNull(TitleShare.content(manga, shareCovers = true, source = mangaDex))
        assertEquals(base.copy(coverUrl = "https://cdn.example/op.jpg", source = mangaDex), withCover)
        val noCover = checkNotNull(TitleShare.content(manga, shareCovers = false, source = mangaDex))
        assertNull(noCover.coverUrl)
        assertEquals(mangaDex, noCover.source)
        // Local files and custom covers never leave the device, even with covers on.
        val local = TitleShare.content(manga.copy(thumbnailUrl = "file:///sdcard/c.jpg"), true, mangaDex)
        assertNull(local?.coverUrl)
        // Nothing to share for a local title.
        assertNull(TitleShare.content(manga.copy(source = 0L), true, null))
    }

    @Test
    fun `the payload sends the source with its URL`() {
        val payload = checkNotNull(TitleShare.content(manga, true, mangaDex)).payload()
        assertEquals(
            mapOf(
                "id" to manga.source.toString(),
                "name" to "MangaDex",
                "lang" to "en",
                "pkg" to "eu.kanade.ext.mangadex",
                "url" to "/title/abc",
            ),
            payload["source"],
        )
    }

    @Test
    fun `the note follows the chat text rule`() {
        assertNull(TitleShare.note("   "))
        assertEquals("read this", TitleShare.note(" read\nthis "))
        assertEquals(500, TitleShare.note("x".repeat(600))!!.length)
    }

    @Test
    fun `friends are listed by name and searched by name or handle`() {
        val bob = SocialProfile("b", "bobby", "Bob")
        val amy = SocialProfile("a", "amy_r", "amy")
        val cat = SocialProfile("c", "cat", "Cat")
        assertEquals(listOf(amy, bob, cat), TitleShare.friends(listOf(cat, bob, amy), ""))
        assertEquals(listOf(bob), TitleShare.friends(listOf(cat, bob, amy), " BOBB "))
        assertEquals(listOf(amy), TitleShare.friends(listOf(cat, bob, amy), "amy_"))
    }

    @Test
    fun `the result says all, some or none were sent, naming who was missed`() {
        val bob = SocialProfile("b", "bob", "Bob")
        val amy = SocialProfile("a", "amy", "Amy")
        val cat = SocialProfile("c", "cat", "Cat")
        assertEquals(ShareSummary.All(3), TitleShare.summary(sent = listOf(bob, amy, cat), failed = emptyList()))
        assertEquals(
            ShareSummary.Partial(sent = 1, total = 3, failed = listOf(amy, cat)),
            TitleShare.summary(sent = listOf(bob), failed = listOf(amy, cat)),
        )
        assertEquals(ShareSummary.None(listOf(bob)), TitleShare.summary(sent = emptyList(), failed = listOf(bob)))
        assertEquals(listOf("a", "c"), ShareSummary.Partial(1, 3, listOf(amy, cat)).stillPicked())
        assertEquals(emptyList<String>(), ShareSummary.All(2).stillPicked())
    }
}
