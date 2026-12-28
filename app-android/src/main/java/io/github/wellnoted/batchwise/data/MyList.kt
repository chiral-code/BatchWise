package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.backup.MyListItem
import kotlinx.serialization.builtins.ListSerializer
import java.util.UUID

/**
 * This person's own shopping list, apart from every household's: only what they type, seen by nobody
 * else. It stays on the phone (and in its backups), so it works without a server and is the same
 * whichever household the phone belongs to.
 */
object MyList {
    private const val META = "my_list"
    private val ITEMS = ListSerializer(MyListItem.serializer())

    fun items(store: Store): List<MyListItem> = store.meta(META)?.takeIf { it.isNotBlank() }?.let { AppJson.decodeFromString(ITEMS, it) }.orEmpty()

    fun set(store: Store, items: List<MyListItem>) = store.setMeta(META, AppJson.encodeToString(ITEMS, items))

    /** What to put back to undo an edit: only what it changed, so edits made since stay. */
    class Edit(private val store: Store, private val before: List<MyListItem>, private val changed: Set<String>) {
        fun undo() = store.atomically {
            val was = before.filter { it.id in changed }.associateBy { it.id }
            val now = items(store).mapNotNull { if (it.id in changed) was[it.id] else it }
            // What was taken off goes back about where it stood.
            val back = before.withIndex().filter { (_, x) -> x.id in changed && now.none { it.id == x.id } }
            set(store, now.toMutableList().apply { back.forEach { (i, x) -> add(i.coerceAtMost(size), x) } })
        }
    }

    private fun edit(store: Store, change: (List<MyListItem>) -> List<MyListItem>): Edit = store.atomically {
        val before = items(store)
        val after = change(before)
        if (after != before) set(store, after)
        Edit(store, before, ((before - after.toSet()) + (after - before.toSet())).map { it.id }.toSet())
    }

    fun add(store: Store, name: String): Edit {
        require(name.isNotBlank()) { "the item needs a name" }
        return edit(store) { it + MyListItem("m-" + UUID.randomUUID().toString().take(8), name.trim()) }
    }

    fun check(store: Store, id: String, on: Boolean): Edit = edit(store) { l -> l.map { if (it.id == id) it.copy(checked = on) else it } }

    fun rename(store: Store, id: String, name: String): Edit {
        require(name.isNotBlank()) { "the item needs a name" }
        return edit(store) { l -> l.map { if (it.id == id) it.copy(name = name.trim()) else it } }
    }

    fun remove(store: Store, ids: Set<String>): Edit = edit(store) { l -> l.filterNot { it.id in ids } }

    fun asText(items: List<MyListItem>): String = "Shopping list\n\n" + items.joinToString("\n") { "- " + it.name + if (it.checked) " ✓" else "" } + "\n"
}
