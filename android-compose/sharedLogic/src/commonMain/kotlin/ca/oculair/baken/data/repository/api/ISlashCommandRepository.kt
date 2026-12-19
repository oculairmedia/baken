package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.SlashCommand

interface ISlashCommandRepository {
    suspend fun listGlobal(): Result<List<SlashCommand>>
    suspend fun listForAgent(agentId: String): Result<List<SlashCommand>>
    suspend fun installToAgent(agentId: String, skillName: String): Result<Unit>
    suspend fun uninstallFromAgent(agentId: String, skillName: String): Result<Unit>
    suspend fun getGoalStatus(agentId: String): Result<ca.oculair.baken.data.model.GoalStatusResponse>
    suspend fun executeGoalCommand(agentId: String, command: String): Result<String>
}
