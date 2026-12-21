/*
 * SPDX-FileCopyrightText: The AuroraAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.settingslib.spa.framework.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.prismengine.core.BaselineMd3eArchetype
import org.prismengine.core.CollectionRole
import org.prismengine.core.CollectionTopology
import org.prismengine.core.ControlStyle
import org.prismengine.core.LiveTileMeta
import org.prismengine.core.NodeLabel
import org.prismengine.core.PrismAppearance
import org.prismengine.core.PrismArchetype
import org.prismengine.core.PrismCollection
import org.prismengine.core.PrismHost
import org.prismengine.core.PrismNode
import org.prismengine.core.PrismSection
import org.prismengine.core.PrismShell
import org.prismengine.core.ShellTopology
import org.prismengine.core.TileSpan

val LocalPrismSpaAppearance = compositionLocalOf<PrismAppearance?> { null }
val LocalPrismSpaArchetype = compositionLocalOf<PrismArchetype> { BaselineMd3eArchetype }
val LocalPrismSpaPackId = compositionLocalOf<String?> { null }

/**
 * QA-only switch (`Settings.Secure.prism_settings_force_host`) that forces Spa settings pages
 * through [PrismHost] even when the active pack is the MD3E baseline.
 */
val LocalPrismSpaForceHost = compositionLocalOf { false }

internal val LocalPrismSpaCollector = compositionLocalOf<PrismSpaCollector?> { null }

internal fun shouldDelegateSpaToPrismHost(
    archetype: PrismArchetype,
    packId: String? = null,
    forceHost: Boolean = false,
): Boolean {
    if (forceHost) return true
    if (archetype === BaselineMd3eArchetype) return false
    if (packId != null && packId != BaselineMd3eArchetype.ID) return true
    val recipe = archetype.recipe
    return (recipe.shell != ShellTopology.BottomBar && recipe.shell != ShellTopology.FloatingCapsule) ||
        recipe.collection != CollectionTopology.GroupedCards ||
        recipe.controls != ControlStyle.Expressive
}

@Stable
internal class PrismSpaCollector {
    var sections by mutableStateOf<List<PrismSection>>(emptyList())
        private set

    var captureCompleted by mutableStateOf(false)
        private set

    private val actionCallbacks = HashMap<String, () -> Unit>()
    private val toggleCallbacks = HashMap<String, (Boolean) -> Unit>()
    private val secondaryCallbacks = HashMap<String, () -> Unit>()
    private val sliderChangeCallbacks = HashMap<String, (Float) -> Unit>()
    private val sliderFinishedCallbacks = HashMap<String, () -> Unit>()

    private var defaultTitle: String = ""
    private val pendingSections = mutableListOf<SectionDraft>()
    private var currentSection: SectionDraft? = null
    private var currentCollection: CollectionDraft? = null
    private var nodeCounter: Int = 0
    private var lastFingerprint: Int = 0

    private class SectionDraft(
        val id: String,
        val title: String,
        val collections: MutableList<CollectionDraft> = mutableListOf(),
    )

    private class CollectionDraft(
        val id: String,
        val title: String?,
        val role: CollectionRole,
        val nodes: MutableList<PrismNode> = mutableListOf(),
    )

    fun beginFrame(defaultSectionTitle: String) {
        defaultTitle = defaultSectionTitle
        pendingSections.clear()
        currentSection = null
        currentCollection = null
        nodeCounter = 0
    }

    fun beginSection(title: String?) {
        val index = pendingSections.size
        val resolvedTitle = title?.takeIf { it.isNotBlank() } ?: defaultTitle
        val section = SectionDraft(id = "spa_sec_$index", title = resolvedTitle)
        pendingSections += section
        currentSection = section
        currentCollection = null
    }

    fun endSection() {
        currentSection = null
        currentCollection = null
    }

    fun addAction(
        title: String,
        subtitle: String? = null,
        enabled: Boolean = true,
        onClick: (() -> Unit)? = null,
    ) {
        val col = ensureCollection(CollectionRole.PrimaryControls)
        val id = nextNodeId(col.id)
        if (onClick != null) {
            actionCallbacks[id] = onClick
        } else {
            actionCallbacks.remove(id)
        }
        col.nodes += PrismNode.Action(
            label = NodeLabel(
                id = id,
                title = title,
                subtitle = subtitle?.takeIf { it.isNotBlank() },
            ),
            invoke = { actionCallbacks[id]?.invoke() },
            enabled = enabled && onClick != null,
        )
    }

    fun addToggle(
        title: String,
        subtitle: String? = null,
        checked: Boolean,
        enabled: Boolean = true,
        onCheckedChange: ((Boolean) -> Unit)?,
        onSecondaryDetail: (() -> Unit)? = null,
        preferredSpan: TileSpan? = null,
    ) {
        val col = ensureCollection(CollectionRole.PrimaryControls)
        val id = nextNodeId(col.id)
        if (onCheckedChange != null) {
            toggleCallbacks[id] = onCheckedChange
        } else {
            toggleCallbacks.remove(id)
        }
        if (onSecondaryDetail != null) {
            secondaryCallbacks[id] = onSecondaryDetail
        } else {
            secondaryCallbacks.remove(id)
        }
        col.nodes += PrismNode.Toggle(
            label = NodeLabel(
                id = id,
                title = title,
                subtitle = subtitle?.takeIf { it.isNotBlank() },
            ),
            checked = checked,
            onChange = { next -> toggleCallbacks[id]?.invoke(next) },
            liveTile = preferredSpan?.let { LiveTileMeta(preferredSpan = it) },
            onSecondaryDetail = if (onSecondaryDetail != null) {
                { secondaryCallbacks[id]?.invoke() }
            } else {
                null
            },
            enabled = enabled && onCheckedChange != null,
        )
    }

    fun addSlider(
        title: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        steps: Int = 0,
        enabled: Boolean = true,
        onValueChange: ((Float) -> Unit)? = null,
        onValueChangeFinished: (() -> Unit)? = null,
    ) {
        val col = ensureCollection(CollectionRole.PrimaryControls)
        val id = nextNodeId(col.id)
        if (onValueChange != null) {
            sliderChangeCallbacks[id] = onValueChange
        } else {
            sliderChangeCallbacks.remove(id)
        }
        if (onValueChangeFinished != null) {
            sliderFinishedCallbacks[id] = onValueChangeFinished
        } else {
            sliderFinishedCallbacks.remove(id)
        }
        col.nodes += PrismNode.Slider(
            label = NodeLabel(id = id, title = title),
            value = value.coerceIn(range.start, range.endInclusive),
            range = range,
            onChange = { next -> sliderChangeCallbacks[id]?.invoke(next) },
            steps = steps,
            onFinished = if (onValueChangeFinished != null) {
                { sliderFinishedCallbacks[id]?.invoke() }
            } else {
                null
            },
            enabled = enabled && onValueChange != null,
        )
    }

    fun addInfo(title: String, value: String = "") {
        val section = ensureSection()
        val existing = section.collections.lastOrNull { it.role == CollectionRole.Details }
        val col = existing ?: CollectionDraft(
            id = "${section.id}_details_${section.collections.size}",
            title = null,
            role = CollectionRole.Details,
        ).also { section.collections += it }
        val id = nextNodeId(col.id)
        col.nodes += PrismNode.Metric(
            label = NodeLabel(id = id, title = title),
            value = value,
        )
    }

    fun commitFrame() {
        val built = pendingSections.mapNotNull { sec ->
            val cols = sec.collections.mapNotNull { col ->
                if (col.nodes.isEmpty()) {
                    null
                } else {
                    PrismCollection(
                        id = col.id,
                        title = col.title,
                        nodes = col.nodes.toList(),
                        role = col.role,
                    )
                }
            }
            if (cols.isEmpty()) {
                null
            } else {
                PrismSection(
                    id = sec.id,
                    title = sec.title,
                    icon = "",
                    collections = cols,
                )
            }
        }
        val fp = computeFingerprint(built)
        if (!captureCompleted || fp != lastFingerprint) {
            lastFingerprint = fp
            sections = built
            captureCompleted = true
        }
    }

    private fun ensureSection(): SectionDraft {
        currentSection?.let { return it }
        pendingSections.lastOrNull()?.let {
            currentSection = it
            return it
        }
        val fallback = SectionDraft(id = "spa_sec_0", title = defaultTitle)
        pendingSections += fallback
        currentSection = fallback
        return fallback
    }

    private fun ensureCollection(role: CollectionRole): CollectionDraft {
        currentCollection?.let { if (it.role == role) return it }
        val section = ensureSection()
        val last = section.collections.lastOrNull()
        if (last != null && last.role == role) {
            currentCollection = last
            return last
        }
        val created = CollectionDraft(
            id = "${section.id}_col_${section.collections.size}",
            title = null,
            role = role,
        )
        section.collections += created
        currentCollection = created
        return created
    }

    private fun nextNodeId(prefix: String): String = "${prefix}_n${nodeCounter++}"

    private fun computeFingerprint(sections: List<PrismSection>): Int {
        var h = 17
        for (s in sections) {
            h = 31 * h + s.id.hashCode()
            h = 31 * h + s.title.hashCode()
            for (c in s.collections) {
                h = 31 * h + c.id.hashCode()
                h = 31 * h + c.role.ordinal
                for (n in c.nodes) {
                    h = 31 * h + n.id.hashCode()
                    h = 31 * h + n.kind.ordinal
                    h = 31 * h + n.title.hashCode()
                    h = 31 * h + (n.label.subtitle?.hashCode() ?: 0)
                    when (n) {
                        is PrismNode.Toggle -> {
                            h = 31 * h + (if (n.checked) 1 else 0)
                            h = 31 * h + (if (n.enabled) 1 else 0)
                            h = 31 * h + (if (n.onSecondaryDetail != null) 1 else 0)
                        }
                        is PrismNode.Action -> {
                            h = 31 * h + (n.value?.hashCode() ?: 0)
                            h = 31 * h + (if (n.enabled) 1 else 0)
                        }
                        is PrismNode.Slider -> {
                            h = 31 * h + n.value.toBits()
                            h = 31 * h + n.steps
                            h = 31 * h + (if (n.enabled) 1 else 0)
                        }
                        is PrismNode.Metric -> {
                            h = 31 * h + n.value.hashCode()
                        }
                        else -> Unit
                    }
                }
            }
        }
        return h
    }
}

@Composable
internal fun PrismSpaHost(
    shell: PrismShell,
    modifier: Modifier = Modifier,
) {
    PrismHost(
        shell = shell,
        archetype = LocalPrismSpaArchetype.current,
        modifier = modifier,
    )
}

@Composable
internal fun PrismSpaCapture(
    collector: PrismSpaCollector,
    defaultSectionTitle: String,
    content: @Composable () -> Unit,
) {
    collector.beginFrame(defaultSectionTitle)
    CompositionLocalProvider(LocalPrismSpaCollector provides collector) {
        Box(modifier = Modifier.size(0.dp)) {
            content()
        }
    }
    SideEffect {
        collector.commitFrame()
    }
}

@Composable
internal fun PrismSpaCaptureColumn(
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.size(0.dp)) {
        content()
    }
}
