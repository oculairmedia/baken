package com.letta.mobile.ui.shell.pages.memory

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.ui.memory.EXTERNAL_PREFIX

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.memory.memfs.MemfsFile
import com.letta.mobile.data.memory.memfs.MemfsTab

internal class MemoryExplorer {
    private var showing by mutableStateOf(false)
    private var query by mutableStateOf("")
    var path by mutableStateOf<String?>(null)
        private set

    fun browse(topic: String) {
        query = topic
        path = null
        showing = true
    }

    fun preview(file: String) {
        path = file
        showing = true
    }

    fun edit(binding: MemoryWorkspaceBinding) {
        val selected = path ?: return
        if (selected !in externalPaths(binding.memory.parity.memory.selectedAgentId?.let(::AgentId), binding.files)) return
        showing = false
        binding.filesActions.selectTab(MemfsTab.Files)
        binding.filesActions.openFile(selected)
        binding.onViewChange(MemoryWorkspaceView.Files)
    }

    @Composable
    fun SearchButton() {
        com.letta.mobile.ui.components.foundation.LettaChipTab(
            text = "Search", active = showing, onClick = { browse("") }, role = androidx.compose.ui.semantics.Role.Button,
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun Content(binding: MemoryWorkspaceBinding, paths: List<String>) {
        if (!showing) return
        val file = binding.files.files.firstOrNull { it.path == path && it.path in paths }
        ModalBottomSheet(onDismissRequest = { showing = false }) {
            if (file == null) Results(binding, paths) else Preview(file, binding)
        }
    }

    @Composable
    private fun Results(binding: MemoryWorkspaceBinding, paths: List<String>) {
        val nodes = binding.memory.view.nodes.filter { it.title.contains(query, ignoreCase = true) }
        val matches = paths.filter { it.contains(query, ignoreCase = true) }
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            label = { Text("Search memory") }, modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
        LazyColumn {
            if (nodes.isEmpty() && matches.isEmpty()) item { Text("No matches", Modifier.padding(16.dp)) }
            items(nodes, key = { it.id }) { node ->
                TextButton(onClick = { showing = false; binding.memoryActions.selectNode(node.id) }) { Text(node.title) }
            }
            if (matches.isNotEmpty()) item { Text("Deferred", Modifier.padding(16.dp), style = MaterialTheme.typography.labelLarge) }
            items(matches, key = { EXTERNAL_PREFIX + it }) { file ->
                TextButton(onClick = { preview(file) }) { Text(file) }
            }
        }
    }

    @Composable
    private fun Preview(file: MemfsFile, binding: MemoryWorkspaceBinding) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text("Deferred · ${file.sizeBytes} bytes", style = MaterialTheme.typography.labelLarge)
            Text(file.path, style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { edit(binding) }) { Text("Open in editor") }
            val body = file.body.ifBlank { file.description ?: "Open in editor to read this file" }
            Text(body, Modifier.verticalScroll(rememberScrollState()))
        }
    }
}
