package com.letta.mobile.ui.text

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import io.github.linreal.cascade.editor.core.Block
import io.github.linreal.cascade.editor.core.BlockContent
import io.github.linreal.cascade.editor.core.BlockType
import io.github.linreal.cascade.editor.registry.BlockCallbacks
import io.github.linreal.cascade.editor.registry.BlockRegistry
import io.github.linreal.cascade.editor.registry.BlockRenderer
import io.github.linreal.cascade.editor.state.BlockTextStates
import io.github.linreal.cascade.editor.ui.renderers.TextBlockRenderer

/** Keeps one registry per editor and wraps its prose renderers when the host provides a checker. */
@Composable
internal fun rememberSpellcheckedBlockRegistry(textStates: BlockTextStates, createRegistry: () -> BlockRegistry): BlockRegistry {
    val spellcheck = LocalSpellcheckTextFieldWrapper.current
    return remember(textStates, spellcheck, createRegistry) {
        val registry = createRegistry()
        if (spellcheck == null) registry else registry.bindCanvasSpellcheck(textStates)
    }
}

private fun BlockRegistry.bindCanvasSpellcheck(textStates: BlockTextStates): BlockRegistry = apply {
    for (descriptor in getAllDescriptors()) {
        val renderer = getRenderer(descriptor.typeId) as? TextBlockRenderer ?: continue
        if (descriptor.typeId != BlockType.Code.typeId) {
            registerRenderer(descriptor.typeId, SpellcheckedCanvasBlock(renderer, textStates))
        }
    }
}

private class SpellcheckedCanvasBlock(
    private val renderer: TextBlockRenderer,
    private val textStates: BlockTextStates,
) : BlockRenderer<BlockType> by renderer {
    @Composable
    override fun Render(
        block: Block,
        isSelected: Boolean,
        isFocused: Boolean,
        modifier: Modifier,
        callbacks: BlockCallbacks,
    ) {
        val text = block.content as? BlockContent.Text
        if (text == null) {
            renderer.Render(block, isSelected, isFocused, modifier, callbacks)
            return
        }
        // TextBlockField uses this same state. Cascade's observers persist the edit and maintain spans.
        // Keep the wrapper mounted across focus changes so the underlying field keeps its input session.
        val field = remember(textStates, block.id) { textStates.getOrCreate(block.id, text.text) }
        SpellcheckTextField(field) { renderer.Render(block, isSelected, isFocused, modifier, callbacks) }
    }
}
