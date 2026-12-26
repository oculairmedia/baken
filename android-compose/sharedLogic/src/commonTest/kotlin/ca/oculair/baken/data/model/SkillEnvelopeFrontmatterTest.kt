package ca.oculair.baken.data.model

import kotlin.test.Test
import kotlin.test.assertNull

class SkillEnvelopeFrontmatterTest {
    @Test
    fun rejectsMissingContentAndFieldsOutsideFrontmatter() {
        assertNull(parseSkillEnvelope(null))
        assertNull(parseSkillEnvelope("<demo>\nname: demo\n---\ndescription: late\n</demo>"))
        assertNull(parseSkillEnvelope("<demo>\ndescription: demo\n</demo>"))
        val padding = "ignored\n".repeat(9)
        assertNull(parseSkillEnvelope("<demo>\nname: demo\n${padding}description: late\n</demo>"))
    }
}
