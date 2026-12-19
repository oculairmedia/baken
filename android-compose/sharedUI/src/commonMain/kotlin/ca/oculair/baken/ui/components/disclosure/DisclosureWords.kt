package ca.oculair.baken.ui.components.disclosure

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.ui.components.line.LineDisclosure
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.rememberResourceEnvironment

// letta-mobile-zwe03: CI run 50289339439 hung 55 minutes on this deadlock.
/**
 * A disclosure's words ("Expand", "Collapsed"), read without ever blocking the composing thread.
 *
 * `stringResource` parks the composing thread until the string is read. Compose Multiplatform 1.13
 * starts that read on the calling thread's unconfined event loop, so when composition itself runs
 * inside an active unconfined loop (a test rule's frame clock woken by a collector on another
 * thread), the read is queued behind the parked thread and never runs: the thread holds the
 * composition lock for good and the Activity's dispose waits on it forever (CMP-11210, fixed
 * upstream only from 1.14.0-alpha01). These words are on every line with a chevron, so they come
 * from a suspending read instead: a word already read for this environment (locale, theme, density)
 * is returned at once; until the first read lands the line says [fallback], the English text of the
 * same resource (the words the chevron's own default uses).
 */
@Composable
internal fun disclosureWord(resource: StringResource, fallback: String): String {
    val environment = rememberResourceEnvironment()
    DisclosureWords.cached(environment, resource)?.let { return it }
    var read by remember(resource, environment) { mutableStateOf<String?>(null) }
    LaunchedEffect(resource, environment) { read = DisclosureWords.read(environment, resource) }
    return read ?: fallback
}

/** What flipping [disclosure] will do: its collapse label while open, its expand label while closed. */
@Composable
internal fun disclosureActionWord(disclosure: LineDisclosure): String =
    if (disclosure.expanded) disclosureWord(disclosure.labels.collapse, "Collapse")
    else disclosureWord(disclosure.labels.expand, "Expand")

/** Whether [disclosure] is open, as spoken: its expanded or collapsed state label. */
@Composable
internal fun disclosureStateWord(disclosure: LineDisclosure): String =
    if (disclosure.expanded) disclosureWord(disclosure.labels.expandedState, "Expanded")
    else disclosureWord(disclosure.labels.collapsedState, "Collapsed")

/** The disclosure words read so far, per environment (locale, theme, density) and resource. */
internal object DisclosureWords {
    private val lock = SynchronizedObject()
    private val words = HashMap<Pair<ResourceEnvironment, StringResource>, String>()

    fun cached(environment: ResourceEnvironment, resource: StringResource): String? =
        synchronized(lock) { words[environment to resource] }

    suspend fun read(environment: ResourceEnvironment, resource: StringResource): String =
        getString(environment, resource).also { word -> synchronized(lock) { words[environment to resource] = word } }
}
