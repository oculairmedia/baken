package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.profile.AgentProfileTransaction
import ca.oculair.baken.data.node.control.profile.MissingAgentProfiles
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CancellationException

internal class ManagedProfileControl(
    private val root: Path,
    private val bindings: Map<String, String>,
    private val adopted: (AgentId) -> Boolean,
    private val held: () -> Boolean,
    private val busy: (AgentId) -> Boolean,
) {
    fun answer(agent: AgentId, restore: Boolean): String = try {
        when {
            adopted(agent) -> "refused: agent is already adopted"
            !restore && bindings.isEmpty() -> "refused: no model profiles installed"
            busy(agent) -> "refused: agent is busy"
            else -> transact(agent, restore)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (missing: MissingAgentProfiles) {
        "refused: ${missing.message.orEmpty().filterNot(Char::isISOControl)}"
    } catch (_: IOException) {
        "refused: profile records unavailable"
    } catch (_: IllegalStateException) {
        "refused: profile writer unavailable or agent busy"
    } catch (_: IllegalArgumentException) {
        "refused: invalid profile records or ambiguous binding"
    }

    private fun transact(agent: AgentId, restore: Boolean): String {
        val transaction = AgentProfileTransaction(root, agent, { held() && !adopted(agent) }, { busy(agent) })
        val changed = if (restore) transaction.restore() else transaction.switch(bindings)
        return "changed=$changed\nok"
    }
}
