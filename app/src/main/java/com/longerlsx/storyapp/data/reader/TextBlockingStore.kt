package com.longerlsx.storyapp.data.reader

import android.content.Context
import com.longerlsx.storyapp.data.book.writeFileAtomically
import java.io.File
import java.util.Properties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class TextBlockUndo internal constructor(internal val changes: List<Change>) {
    internal data class Change(val index: Int, val before: TextBlockRule?, val after: TextBlockRule?) {
        val key get() = (before ?: requireNotNull(after)).key
    }
}

/** One committed list is shared by the reader and the playback service. Undo is intentionally transient. */
class TextBlockRules(rootDir: File) {
    private val file = File(rootDir, "text-block-rules.properties")
    private val state = MutableStateFlow(read())
    val rules = state.asStateFlow()

    @Synchronized
    fun add(candidates: List<TextBlockRule>): TextBlockUndo? {
        if (candidates.any { !it.valid }) return null
        val next = state.value.toMutableList()
        val changes = mutableListOf<TextBlockUndo.Change>()
        for (candidate in candidates.distinctBy { it.key }) {
            val found = next.indexOfFirst { it.key == candidate.key }
            val previous = next.getOrNull(found)
            if (previous?.enabled == true) continue
            val active = (previous ?: candidate).copy(enabled = true)
            val index = if (found < 0) next.size else found
            if (found < 0) next.add(active) else next[index] = active
            changes += TextBlockUndo.Change(index, previous, active)
        }
        if (changes.isEmpty()) return null
        persist(next)
        return TextBlockUndo(changes)
    }

    @Synchronized
    fun setEnabled(rule: TextBlockRule, enabled: Boolean) {
        val next = state.value.toMutableList()
        val index = next.indexOfFirst { it.key == rule.key }
        if (index < 0 || next[index].enabled == enabled) return
        next[index] = next[index].copy(enabled = enabled)
        persist(next)
    }

    @Synchronized
    fun delete(rule: TextBlockRule): TextBlockUndo? {
        val next = state.value.toMutableList()
        val index = next.indexOfFirst { it.key == rule.key }
        if (index < 0) return null
        val removed = next.removeAt(index)
        persist(next)
        return TextBlockUndo(listOf(TextBlockUndo.Change(index, removed, null)))
    }

    @Synchronized
    fun undo(undo: TextBlockUndo) {
        val next = state.value.toMutableList()
        for (change in undo.changes.asReversed()) {
            val index = next.indexOfFirst { it.key == change.key }
            if (next.getOrNull(index) != change.after) continue
            if (change.before == null) next.removeAt(index)
            else if (index >= 0) next[index] = change.before
            else next.add(change.index.coerceAtMost(next.size), change.before)
        }
        if (next != state.value) persist(next)
    }

    private fun read(): List<TextBlockRule> {
        if (!file.exists()) return emptyList()
        val props = Properties()
        file.inputStream().use(props::load)
        return props.stringPropertyNames().mapNotNull { it.removePrefix("text.").toIntOrNull() }.sorted().mapNotNull { i ->
            val text = props.getProperty("text.$i") ?: return@mapNotNull null
            TextBlockRule(
                text = text,
                varyUrl = props.getProperty("url.$i").toBoolean(),
                varyNumber = props.getProperty("number.$i").toBoolean(),
                enabled = props.getProperty("on.$i", "true").toBoolean(),
            ).takeIf { it.valid }
        }.distinctBy { it.key }
    }

    private fun persist(next: List<TextBlockRule>) {
        val props = Properties()
        next.forEachIndexed { i, rule ->
            props.setProperty("text.$i", rule.text)
            props.setProperty("url.$i", rule.varyUrl.toString())
            props.setProperty("number.$i", rule.varyNumber.toString())
            props.setProperty("on.$i", rule.enabled.toString())
        }
        writeFileAtomically(file) { props.store(it, null) }
        state.value = next.toList()
    }

    companion object {
        private var instance: TextBlockRules? = null

        @Synchronized
        fun forContext(context: Context): TextBlockRules = instance ?: TextBlockRules(
            context.applicationContext.filesDir,
        ).also { instance = it }
    }
}
