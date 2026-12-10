package com.letta.mobile.cli.commands

import kotlinx.serialization.Serializable

/** The three stage samples of one build on one clip, every valid call and every turn. */
@Serializable
internal data class StageSamples(
    val liveStartToSessionCreatedMs: List<Long>,
    val speechStoppedToResponseCreatedMs: List<Long>,
    val responseCreatedToFirstDeltaMs: List<Long>,
) {
    /** Medians of each stage; null for a stage with no sample. */
    fun medians(): StageMedians = StageMedians(
        liveStartToSessionCreatedMs.median(), speechStoppedToResponseCreatedMs.median(), responseCreatedToFirstDeltaMs.median(),
    )
}

/** Medians of [StageSamples]. */
@Serializable
internal data class StageMedians(
    val liveStartToSessionCreatedMs: Double?,
    val speechStoppedToResponseCreatedMs: Double?,
    val responseCreatedToFirstDeltaMs: Double?,
)

/** One build on one clip: how many calls were valid, the samples and the distinct event-type structures seen. */
@Serializable
internal data class BuildClipSummary(
    val build: String,
    val clip: String,
    val attempts: Int,
    val validCalls: Int,
    val samples: StageSamples,
    val medians: StageMedians,
    /** Each distinct structure (event types in order, runs of reply deltas folded) with the number of valid calls that had it. */
    val structures: List<StructureCount>,
    val failureCounts: Map<String, Int>,
)

/** A structure and how many calls had it. */
@Serializable
internal data class StructureCount(val structure: List<String>, val calls: Int)

/** The comparison of two builds' structures on one clip. */
@Serializable
internal data class StructureComparison(
    val clip: String,
    val baseline: String,
    val candidate: String,
    val onlyInBaseline: List<List<String>>,
    val onlyInCandidate: List<List<String>>,
    val sharedStructures: Int,
    /** Event types seen in any valid call of one build and never in the other's. */
    val typesOnlyInBaseline: List<String>,
    val typesOnlyInCandidate: List<String>,
    val identicalSets: Boolean,
)

/** The whole run's verdicts. */
@Serializable
internal data class ProofSummary(
    val perBuildClip: List<BuildClipSummary>,
    val perBuild: List<BuildClipSummary>,
    val comparisons: List<StructureComparison>,
)

/** Folds the call records of a run into medians and structure comparisons. */
internal object ProofSummaries {
    fun of(records: List<CallRecord>, baseline: String, candidate: String): ProofSummary {
        val builds = records.map { it.build }.distinct()
        val clips = records.map { it.clip }.distinct()
        val perClip = builds.flatMap { b -> clips.map { c -> summarize(b, c, records.filter { it.build == b && it.clip == c }) } }
        val pooled = builds.map { b -> summarize(b, "all", records.filter { it.build == b }) }
        val compared = clips.map { c -> compare(c, baseline, candidate, records.filter { it.clip == c }) } +
            compare("all", baseline, candidate, records)
        return ProofSummary(perClip, pooled, compared)
    }

    private fun summarize(build: String, clip: String, calls: List<CallRecord>): BuildClipSummary {
        val valid = calls.filter { it.valid }
        val samples = StageSamples(
            liveStartToSessionCreatedMs = valid.mapNotNull { it.liveStartToSessionCreatedMs },
            speechStoppedToResponseCreatedMs = valid.flatMap { it.stops }.mapNotNull { it.speechStoppedToResponseCreatedMs },
            responseCreatedToFirstDeltaMs = valid.flatMap { it.replies }.mapNotNull { it.responseCreatedToFirstDeltaMs },
        )
        val failures = calls.filterNot { it.valid }.flatMap { it.failures }.groupingBy { it }.eachCount()
        return BuildClipSummary(
            build = build, clip = clip, attempts = calls.size, validCalls = valid.size, samples = samples,
            medians = samples.medians(), structures = structuresOf(valid), failureCounts = failures,
        )
    }

    private fun structuresOf(valid: List<CallRecord>): List<StructureCount> =
        valid.groupingBy { it.signature }.eachCount().map { StructureCount(it.key, it.value) }.sortedByDescending { it.calls }

    private fun compare(clip: String, baseline: String, candidate: String, calls: List<CallRecord>): StructureComparison {
        val base = calls.filter { it.valid && it.build == baseline }
        val cand = calls.filter { it.valid && it.build == candidate }
        val baseSets = base.map { it.signature }.toSet()
        val candSets = cand.map { it.signature }.toSet()
        val baseTypes = base.flatMap { it.eventTypes }.toSet()
        val candTypes = cand.flatMap { it.eventTypes }.toSet()
        return StructureComparison(
            clip = clip, baseline = baseline, candidate = candidate,
            onlyInBaseline = (baseSets - candSets).toList(), onlyInCandidate = (candSets - baseSets).toList(),
            sharedStructures = baseSets.intersect(candSets).size,
            typesOnlyInBaseline = (baseTypes - candTypes).sorted(), typesOnlyInCandidate = (candTypes - baseTypes).sorted(),
            identicalSets = baseSets == candSets,
        )
    }
}

/** The median of [this]: the middle value, or the mean of the two middle ones; null when empty. */
internal fun List<Long>.median(): Double? {
    if (isEmpty()) return null
    val sorted = sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[mid].toDouble() else (sorted[mid - 1] + sorted[mid]) / 2.0
}
