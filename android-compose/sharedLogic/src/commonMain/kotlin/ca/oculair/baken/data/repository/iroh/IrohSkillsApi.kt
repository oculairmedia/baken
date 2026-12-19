package ca.oculair.baken.data.repository.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.skills.Skill
import ca.oculair.baken.data.skills.SkillsApi

class IrohSkillsApi(
    private val directory: IrohAdminRpcAgentDirectory,
) : SkillsApi {
    override suspend fun listSkills(): List<Skill> = directory.listSkills()

    override suspend fun listAgentSkills(agentId: String): List<Skill> = directory.listSkills(AgentId(agentId))

    override suspend fun installSkill(agentId: String, skillName: String) {
        directory.installSkill(AgentId(agentId), SkillName(skillName))
    }

    override suspend fun uninstallSkill(agentId: String, skillName: String) {
        directory.uninstallSkill(AgentId(agentId), SkillName(skillName))
    }
}
