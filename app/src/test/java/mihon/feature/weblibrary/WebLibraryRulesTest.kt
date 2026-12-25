package mihon.feature.weblibrary

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class WebLibraryRulesTest {

    private val userCategories = setOf(3L, 4L)

    @Test
    fun `given categories are used, the default category is the empty list`() {
        assertEquals(listOf(3L), WebLibraryRules.categoriesForAdd(listOf(3), userCategories, defaultCategory = 4))
        assertEquals(emptyList<Long>(), WebLibraryRules.categoriesForAdd(emptyList(), userCategories, 4))
        // "0" is the default category itself; duplicates count once.
        assertEquals(listOf(3L, 4L), WebLibraryRules.categoriesForAdd(listOf(0, 3, 3, 4), userCategories, 4))
    }

    @Test
    fun `an unknown category is not found`() {
        val error = assertThrows<WebLibraryException> {
            WebLibraryRules.categoriesForAdd(listOf(3, 9), userCategories, defaultCategory = 0)
        }
        assertEquals(WebLibraryException.NOT_FOUND, error.code)
    }

    @Test
    fun `without categories the app's default category setting decides, and always ask means default`() {
        assertEquals(listOf(4L), WebLibraryRules.categoriesForAdd(null, userCategories, defaultCategory = 4))
        assertEquals(emptyList<Long>(), WebLibraryRules.categoriesForAdd(null, userCategories, defaultCategory = 0))
        assertEquals(emptyList<Long>(), WebLibraryRules.categoriesForAdd(null, userCategories, defaultCategory = -1))
        // A deleted category falls back to the default one, like the app.
        assertEquals(emptyList<Long>(), WebLibraryRules.categoriesForAdd(null, userCategories, defaultCategory = 7))
        assertEquals(emptyList<Long>(), WebLibraryRules.categoriesForAdd(null, emptySet(), defaultCategory = 4))
    }

    @Test
    fun `editing categories of a library title replaces them and keeps it a favorite as it was`() {
        // Given categories replace the title's; [] (or just "0") is the default category.
        assertEquals(
            WebAddChange(addFavorite = false, categories = listOf(4L)),
            WebLibraryRules.addChange(inLibrary = true, listOf(4), userCategories, defaultCategory = 3),
        )
        assertEquals(
            WebAddChange(addFavorite = false, categories = emptyList()),
            WebLibraryRules.addChange(inLibrary = true, emptyList(), userCategories, defaultCategory = 3),
        )
        assertEquals(
            WebAddChange(addFavorite = false, categories = emptyList()),
            WebLibraryRules.addChange(inLibrary = true, listOf(0), userCategories, defaultCategory = 3),
        )
        // Null leaves them unchanged; the default category setting doesn't apply to a title already added.
        assertEquals(
            WebAddChange(addFavorite = false, categories = null),
            WebLibraryRules.addChange(inLibrary = true, null, userCategories, defaultCategory = 3),
        )
        val error = assertThrows<WebLibraryException> {
            WebLibraryRules.addChange(inLibrary = true, listOf(9), userCategories, defaultCategory = 3)
        }
        assertEquals(WebLibraryException.NOT_FOUND, error.code)
    }

    @Test
    fun `adding a new title marks it a favorite with given or default categories`() {
        assertEquals(
            WebAddChange(addFavorite = true, categories = listOf(3L)),
            WebLibraryRules.addChange(inLibrary = false, null, userCategories, defaultCategory = 3),
        )
        assertEquals(
            WebAddChange(addFavorite = true, categories = emptyList()),
            WebLibraryRules.addChange(inLibrary = false, emptyList(), userCategories, defaultCategory = 3),
        )
        assertEquals(
            WebAddChange(addFavorite = true, categories = listOf(4L)),
            WebLibraryRules.addChange(inLibrary = false, listOf(4), userCategories, defaultCategory = 3),
        )
    }

    @Test
    fun `a title is fetched from the source like opening it in the app`() {
        assertNull(WebLibraryRules.fetchPlan(initialized = true, chapterCount = 12))
        assertEquals(WebFetchPlan(details = true, chapters = true), WebLibraryRules.fetchPlan(false, 0))
        assertEquals(WebFetchPlan(details = false, chapters = true), WebLibraryRules.fetchPlan(true, 0))
        assertEquals(WebFetchPlan(details = true, chapters = false), WebLibraryRules.fetchPlan(false, 5))
    }

    @Test
    fun `details fetch only browsed titles, never library ones`() {
        assertNull(WebLibraryRules.detailsFetchPlan(inLibrary = true, initialized = false, chapterCount = 0))
        assertEquals(
            WebFetchPlan(details = true, chapters = true),
            WebLibraryRules.detailsFetchPlan(inLibrary = false, initialized = false, chapterCount = 0),
        )
        assertNull(WebLibraryRules.detailsFetchPlan(inLibrary = false, initialized = true, chapterCount = 3))
    }
}
