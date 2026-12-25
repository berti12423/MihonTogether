package mihon.feature.weblibrary

import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class WebLibraryFiltersTest {

    private class Header(name: String) : Filter.Header(name)
    private class Separator : Filter.Separator()
    private class Text(name: String) : Filter.Text(name)
    private class CheckBox(name: String, state: Boolean = false) : Filter.CheckBox(name, state)
    private class TriState(name: String) : Filter.TriState(name)
    private class Select(name: String, values: Array<Any>, state: Int = 0) : Filter.Select<Any>(name, values, state)
    private class Sort(name: String, values: Array<String>, state: Selection? = null) :
        Filter.Sort(name, values, state)
    private class Group(name: String, state: List<Any>) : Filter.Group<Any>(name, state)

    private class Status(private val label: String) {
        override fun toString() = label
    }

    /** One of each type, with a group of every child type. */
    private fun filters(): List<Filter<*>> = listOf(
        Header("Search tips"),
        Separator(),
        Text("Author"),
        CheckBox("Completed only"),
        TriState("Oneshot"),
        Select("Status", arrayOf(Status("Any"), Status("Ongoing"), Status("Done")), state = 1),
        Sort("Sort by", arrayOf("Popular", "Latest"), Filter.Sort.Selection(0, false)),
        Group(
            "Genres",
            listOf(
                TriState("Action"),
                CheckBox("Romance", state = true),
                Text("Tag"),
                Select("Year", arrayOf("Any", "2024")),
                Sort("Order", arrayOf("A-Z")),
            ),
        ),
    )

    private fun json(text: String): JsonArray = Json.parseToJsonElement(text).jsonArray

    @Test
    fun `every filter type is written in order, with groups nested`() {
        val expected = json(
            """
            [
              {"type": "header", "name": "Search tips"},
              {"type": "separator"},
              {"type": "text", "name": "Author", "state": ""},
              {"type": "checkbox", "name": "Completed only", "state": false},
              {"type": "tristate", "name": "Oneshot", "state": 0},
              {"type": "select", "name": "Status", "values": ["Any", "Ongoing", "Done"], "state": 1},
              {"type": "sort", "name": "Sort by", "values": ["Popular", "Latest"],
               "state": {"index": 0, "ascending": false}},
              {"type": "group", "name": "Genres", "filters": [
                {"type": "tristate", "name": "Action", "state": 0},
                {"type": "checkbox", "name": "Romance", "state": true},
                {"type": "text", "name": "Tag", "state": ""},
                {"type": "select", "name": "Year", "values": ["Any", "2024"], "state": 0},
                {"type": "sort", "name": "Order", "values": ["A-Z"], "state": null}
              ]}
            ]
            """,
        )
        assertEquals(expected, WebLibraryFilters.toJson(filters()))
        assertEquals(JsonArray(emptyList()), WebLibraryFilters.toJson(emptyList()))
    }

    @Test
    fun `states are applied by position, including group children`() {
        val list = filters()
        WebLibraryFilters.apply(
            list,
            json(
                """
                [null, null, "Yamada", true, 2, 2, {"index": 1, "ascending": true},
                 [1, false, "isekai", 1, {"index": 0, "ascending": false}]]
                """,
            ),
        )
        assertEquals("Yamada", list[2].state)
        assertEquals(true, list[3].state)
        assertEquals(2, list[4].state)
        assertEquals(2, list[5].state)
        assertEquals(Filter.Sort.Selection(1, true), list[6].state)
        val children = (list[7] as Group).state.map { (it as Filter<*>).state }
        assertEquals(listOf(1, false, "isekai", 1, Filter.Sort.Selection(0, false)), children)
    }

    @Test
    fun `a sort can be reset to no selection`() {
        val list = filters()
        WebLibraryFilters.apply(list, json("""[null, null, "", false, 0, 0, null, [0, true, "", 0, null]]"""))
        assertNull(list[6].state)
    }

    @Test
    fun `group children of other types are left out on both sides`() {
        val list: List<Filter<*>> =
            listOf(Group("Mixed", listOf(Header("Inside"), CheckBox("A"), Separator(), "not a filter")))
        assertEquals(
            json(
                """[{"type": "group", "name": "Mixed", "filters": [{"type": "checkbox", "name": "A", "state": false}]}]""",
            ),
            WebLibraryFilters.toJson(list),
        )
        WebLibraryFilters.apply(list, json("[[true]]"))
        assertEquals(true, ((list[0] as Group).state[1] as Filter<*>).state)
    }

    @Test
    fun `a different length or a wrong type or range is a bad request`() {
        val valid = """null, null, "", false, 0, 0, null, [0, true, "", 0, null]"""
        val invalid = listOf(
            // Length: top level and inside the group.
            "[$valid, null]",
            """[null, null, "", false, 0, 0, null]""",
            """[null, null, "", false, 0, 0, null, [0, true, "", 0]]""",
            // Types.
            """["x", null, "", false, 0, 0, null, [0, true, "", 0, null]]""",
            """[null, 0, "", false, 0, 0, null, [0, true, "", 0, null]]""",
            """[null, null, 5, false, 0, 0, null, [0, true, "", 0, null]]""",
            """[null, null, "", "true", 0, 0, null, [0, true, "", 0, null]]""",
            """[null, null, "", false, "1", 0, null, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 1.5, null, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 0, 1, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 0, {"index": 0}, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 0, null, {"a": 1}]""",
            """[null, null, "", false, 0, 0, null, [0, null, "", 0, null]]""",
            // Ranges.
            """[null, null, "", false, 3, 0, null, [0, true, "", 0, null]]""",
            """[null, null, "", false, -1, 0, null, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 3, null, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 0, {"index": 2, "ascending": true}, [0, true, "", 0, null]]""",
            """[null, null, "", false, 0, 0, null, [0, true, "", 2, null]]""",
        )
        WebLibraryFilters.apply(filters(), json("[$valid]"))
        invalid.forEach { states ->
            val error = assertThrows<WebLibraryException>(states) { WebLibraryFilters.apply(filters(), json(states)) }
            assertEquals(WebLibraryException.BAD_REQUEST, error.code, states)
        }
    }
}
