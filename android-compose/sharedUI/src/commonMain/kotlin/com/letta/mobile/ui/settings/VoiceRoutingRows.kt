package com.letta.mobile.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import com.letta.mobile.data.settings.SettingsOption
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.voice.routing.VoiceRoutingSettings
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.voice_routing_primary
import com.letta.mobile.sharedui.resources.voice_routing_primary_help
import com.letta.mobile.sharedui.resources.voice_routing_phrase
import com.letta.mobile.sharedui.resources.voice_routing_none
import com.letta.mobile.sharedui.resources.voice_routing_dev_only
import com.letta.mobile.sharedui.resources.voice_routing_sensitivity
import com.letta.mobile.sharedui.resources.voice_routing_sensitivity_help
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Rows backed by the host's routing settings and this device's sensitivity overrides. */
@Composable
internal fun SettingsScope.VoiceRoutingRows(settings: VoiceRoutingSettings) {
    val state by settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    ChoiceRow(SettingsRow.Choice(
        key = "voice-routing-primary",
        title = stringResource(Res.string.voice_routing_primary),
        supporting = stringResource(Res.string.voice_routing_primary_help),
        options = state.agents.map { SettingsOption(it.id.value, it.name) },
        selected = state.primaryAgentId?.value.orEmpty(),
        alwaysList = true,
    ) { chosen -> state.agents.find { it.id.value == chosen }?.let { agent -> scope.launch { settings.setPrimaryAgent(agent.id) } } })
    val none = stringResource(Res.string.voice_routing_none)
    val restricted = stringResource(Res.string.voice_routing_dev_only)
    state.agents.forEach { agent ->
        val assigned = state.assignments.entries.firstOrNull { it.value == agent.id }?.key
        val options = listOf(SettingsOption("", none)) + state.catalog.map { model ->
            SettingsOption(model.modelId.value, if (model.devOnly) "${model.label} ($restricted)" else model.label, model.licence)
        }
        ChoiceRow(SettingsRow.Choice(
            key = "voice-routing-phrase-${agent.id.value}",
            title = stringResource(Res.string.voice_routing_phrase, agent.name),
            options = options,
            selected = assigned?.value.orEmpty(),
            alwaysList = true,
        ) { chosen ->
            val model = state.catalog.find { it.modelId.value == chosen }
            scope.launch {
                if (model != null) settings.assign(model.modelId, agent.id)
                else if (assigned != null) settings.assign(assigned, null)
            }
        })
    }
    state.catalog.filter { it.modelId in state.assignments }.forEach { model ->
        val value = state.sensitivities[model.modelId] ?: model.defaultSensitivity
        val levels = (listOf(0.25f, 0.5f, 0.75f) + value.value).distinct().sorted()
        val options = levels.map { SettingsOption(it.toString(), "${(it * 100).toInt()}%") }
        val selected = value.value
        ChoiceRow(SettingsRow.Choice(
            key = "voice-routing-sensitivity-${model.modelId.value}",
            title = stringResource(Res.string.voice_routing_sensitivity, model.label),
            supporting = stringResource(Res.string.voice_routing_sensitivity_help),
            options = options,
            selected = selected.toString(),
            alwaysList = true,
        ) { chosen -> chosen.toFloatOrNull()?.let { level -> scope.launch { settings.setSensitivity(model.modelId, WakeSensitivity(level)) } } })
    }
}
