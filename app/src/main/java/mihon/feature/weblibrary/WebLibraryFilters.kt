package mihon.feature.weblibrary

import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * A source's filters on the wire (docs/WEB_LIBRARY_PROTOCOL.md, `source.filters` and `source.browse`): written in
 * order, and states applied back by position onto a fresh `getFilterList()`, checking each type and range.
 */
object WebLibraryFilters {
    private const val CHANGED = "The source's filters changed, reload them"

    fun toJson(filters: List<Filter<*>>): JsonArray = buildJsonArray {
        filters.forEach { filter ->
            add(
                if (filter is Filter.Group<*>) {
                    buildJsonObject {
                        put("type", "group")
                        put("name", filter.name)
                        put("filters", JsonArray(children(filter).map(::leaf)))
                    }
                } else {
                    leaf(filter)
                },
            )
        }
    }

    /** Sets each filter's state from [states] (one entry per filter); bad_request when they don't fit. */
    fun apply(filters: List<Filter<*>>, states: JsonArray) {
        if (states.size != filters.size) throw changed()
        filters.zip(states).forEach { (filter, state) ->
            if (filter is Filter.Group<*>) {
                val children = children(filter)
                val childStates = state as? JsonArray ?: throw changed()
                if (childStates.size != children.size) throw changed()
                children.zip(childStates).forEach { (child, childState) -> applyLeaf(child, childState) }
            } else {
                applyLeaf(filter, state)
            }
        }
    }

    /** The children the protocol knows inside a group (text, checkbox, tristate, select, sort), in order. */
    private fun children(group: Filter.Group<*>): List<Filter<*>> = group.state.filterIsInstance<Filter<*>>().filter {
        it is Filter.Text || it is Filter.CheckBox || it is Filter.TriState || it is Filter.Select<*> ||
            it is Filter.Sort
    }

    private fun leaf(filter: Filter<*>): JsonObject = buildJsonObject {
        when (filter) {
            is Filter.Header -> {
                put("type", "header")
                put("name", filter.name)
            }
            is Filter.Separator -> put("type", "separator")
            is Filter.Text -> {
                put("type", "text")
                put("name", filter.name)
                put("state", filter.state)
            }
            is Filter.CheckBox -> {
                put("type", "checkbox")
                put("name", filter.name)
                put("state", filter.state)
            }
            is Filter.TriState -> {
                put("type", "tristate")
                put("name", filter.name)
                put("state", filter.state)
            }
            is Filter.Select<*> -> {
                put("type", "select")
                put("name", filter.name)
                put("values", JsonArray(filter.values.map { JsonPrimitive(it.toString()) }))
                put("state", filter.state)
            }
            is Filter.Sort -> {
                put("type", "sort")
                put("name", filter.name)
                put("values", JsonArray(filter.values.map(::JsonPrimitive)))
                val selection = filter.state
                put(
                    "state",
                    if (selection == null) {
                        JsonNull
                    } else {
                        buildJsonObject {
                            put("index", selection.index)
                            put("ascending", selection.ascending)
                        }
                    },
                )
            }
            // Groups are written by toJson; a group nested in a group isn't part of the protocol.
            is Filter.Group<*> -> throw IllegalArgumentException("Nested group ${filter.name}")
        }
    }

    private fun applyLeaf(filter: Filter<*>, state: JsonElement) {
        when (filter) {
            is Filter.Header, is Filter.Separator -> if (state !is JsonNull) throw changed()
            is Filter.Text -> filter.state = state.string() ?: throw changed()
            is Filter.CheckBox -> filter.state = state.boolean() ?: throw changed()
            is Filter.TriState -> filter.state = state.int()?.takeIf { it in 0..2 } ?: throw changed()
            is Filter.Select<*> -> filter.state = state.int()?.takeIf { it in filter.values.indices } ?: throw changed()
            is Filter.Sort -> filter.state = if (state is JsonNull) null else sortSelection(filter, state)
            is Filter.Group<*> -> throw changed()
        }
    }

    private fun sortSelection(filter: Filter.Sort, state: JsonElement): Filter.Sort.Selection {
        val selection = state as? JsonObject ?: throw changed()
        val index = selection["index"]?.int()?.takeIf { it in filter.values.indices } ?: throw changed()
        val ascending = selection["ascending"]?.boolean() ?: throw changed()
        return Filter.Sort.Selection(index, ascending)
    }

    private fun JsonElement.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonElement.boolean(): Boolean? =
        (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull

    private fun JsonElement.int(): Int? = (this as? JsonPrimitive)?.takeIf {
        !it.isString && it !is JsonNull
    }?.intOrNull

    private fun changed() = WebLibraryException(WebLibraryException.BAD_REQUEST, CHANGED)
}
