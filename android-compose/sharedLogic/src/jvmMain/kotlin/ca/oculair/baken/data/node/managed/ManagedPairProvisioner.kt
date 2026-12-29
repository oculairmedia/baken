package ca.oculair.baken.data.node.managed



import ca.oculair.baken.data.node.core.enrollment.DesktopEnrollment
import ca.oculair.baken.data.node.core.enrollment.LiveDesktopPair
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ManagedPairMember { HOST, DESKTOP }

/** The matched local coordinator selects the two roots; the live enrollment supplies their identities. */
internal class ManagedPairProvisioner(
    private val enrollment: DesktopEnrollment,
    private val hostRoot: Path,
    private val desktopRoot: Path,
) {
    init {
        require(hostRoot.isAbsolute && desktopRoot.isAbsolute)
        require(!hostRoot.startsWith(desktopRoot) && !desktopRoot.startsWith(hostRoot))
    }

    fun authorize(host: String, desktop: String, spec: ManagedRootSpec): Admission =
        Admission.issue(enrollment, host, desktop, spec, hostRoot, desktopRoot)

    internal class Admission private constructor(
        private val enrollment: DesktopEnrollment,
        private val pair: LiveDesktopPair,
        private val bound: ManagedRootSpec,
    ) : ManagedRootAdmission {
        private val issued = System.nanoTime()
        private val used = AtomicBoolean()

        override fun <T : Any> acquire(spec: ManagedRootSpec, use: (String) -> T): T = current(spec) { bytes ->
            check(used.compareAndSet(false, true)) { "Managed admission already used" }
            use(bytes)
        }

        /** Run only bounded, non-suspending admission steps while the slot and route are held. */
        override fun <T : Any> current(spec: ManagedRootSpec, use: (String) -> T): T {
            check(spec == bound) { "Managed admission does not match the root attempt" }
            return checkNotNull(enrollment.withLivePair(pair.desktop) { live ->
                check(live == pair && System.nanoTime() - issued < MAX_AGE_NANOS) { "Stale managed admission" }
                use(live.bytes)
            }) { "Live managed admission is unavailable" }
        }

        companion object {
            private val MAX_AGE_NANOS = Duration.ofSeconds(30).toNanos()

            fun issue(
                enrollment: DesktopEnrollment,
                host: String,
                desktop: String,
                spec: ManagedRootSpec,
                hostRoot: Path,
                desktopRoot: Path,
            ): Admission = checkNotNull(enrollment.withLivePair(desktop) { live ->
                val (identity, root) = when (spec.member) {
                    ManagedPairMember.HOST -> live.host to hostRoot
                    ManagedPairMember.DESKTOP -> live.desktop to desktopRoot
                }
                check(host == live.host && desktop == live.desktop && spec.identity == identity) { "Wrong managed pair identity" }
                check(spec.root.toPath() == root && spec.root.canonicalFile == spec.root) { "Wrong managed pair root" }
                check(spec.membership.toPath() == live.bootstrap) { "Wrong managed enrollment path" }
                Admission(enrollment, live, spec)
            }) { "Live managed admission is unavailable" }
        }
    }
}
