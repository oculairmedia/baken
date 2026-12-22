package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.data.node.membership.AdmissionKey
import ca.oculair.baken.data.node.membership.EnrollmentPort
import ca.oculair.baken.data.node.membership.EnrollmentRecord
import ca.oculair.baken.data.node.membership.MemberState

/** One attempt. Never hold a process lock over suspension or trust a cached admission as a route. */
internal class DesktopAdmission(
    private val slot: DesktopSlot,
    private val authority: DesktopAuthority,
    private val current: (DesktopReceipt) -> Boolean,
    private val activate: (DesktopReceipt) -> Boolean,
) : EnrollmentPort {
    private var checked: DesktopReceipt? = null
    var pinConflict = false
        private set

    override suspend fun previous() = slot.load().record()

    override suspend fun ensure(key: AdmissionKey, cursor: String?): EnrollmentRecord? {
        val pinned = pin(key)
        pinConflict = pinned.core != null && pinned.core != key.core.hex
        if (!matches(pinned, key) || pinned.record()?.cursor != cursor) return null
        val signed = admit(pinned, key)
        val add = signed.add ?: return null
        if (!matches(signed, key) || !authority.verify(signed)) return null
        checked = signed
        return EnrollmentRecord(key, add.id, MemberState.ACTIVE)
    }

    private fun pin(key: AdmissionKey) = slot.update { receipt ->
        val approved = receipt.consent() == key.consent && current(receipt)
        if (receipt.core == null && approved) receipt.copy(core = key.core.hex) else receipt
    }

    private fun admit(pinned: DesktopReceipt, key: AdmissionKey) = slot.update { receipt ->
        if (receipt != pinned || receipt.add != null) return@update receipt
        if (current(receipt)) receipt.copy(add = authority.add(key.core.hex)) else receipt
    }

    private fun matches(receipt: DesktopReceipt, key: AdmissionKey) = current(receipt) &&
        receipt.consent() == key.consent && receipt.core == key.core.hex && receipt.revoke == null

    override suspend fun commit(previous: EnrollmentRecord?, verified: EnrollmentRecord): Boolean {
        var committed = false
        slot.update { receipt ->
            if (receipt != checked || !current(receipt)) return@update receipt
            if (receipt.record() != previous) return@update receipt
            val next = receipt.copy(committed = true)
            committed = next.record() == verified
            if (committed) next else receipt
        }
        return committed
    }

    override suspend fun routeIfCurrent(active: EnrollmentRecord): Boolean {
        var routed = false
        slot.update { receipt ->
            if (receipt == checked?.copy(committed = true) && receipt.record() == active && current(receipt)) {
                slot.publish(authority.genesis, checkNotNull(receipt.add))
                if (current(receipt)) {
                    routed = activate(receipt)
                }
            }
            receipt
        }
        return routed
    }
}
