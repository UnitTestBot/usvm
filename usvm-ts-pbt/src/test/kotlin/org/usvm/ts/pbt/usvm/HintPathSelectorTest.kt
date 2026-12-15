package org.usvm.ts.pbt.usvm

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HintPathSelectorTest {
    @Test
    fun `MIX stays the default and HINT is explicit`() {
        val default = CoverageSelector.configured(value = null)
        val explicit = CoverageSelector.configured(value = "HINT")
        val mixed = CoverageSelector.configured(value = "MIX")

        assertEquals(CoverageSelector.MIX, default)
        assertEquals(default, mixed)
        assertEquals(CoverageSelector.HINT, explicit)
        assertFailsWith<IllegalStateException> { CoverageSelector.configured(value = "unknown") }
    }

    @Test
    fun `only evidence with exact sites enables hints`() {
        val statuses = UsvmCoverageEvidenceStatus.entries

        val hinted = statuses.filter(CoverageSelector.HINT::usesHints)
        val mixed = statuses.filter(CoverageSelector.MIX::usesHints)

        assertEquals(listOf(UsvmCoverageEvidenceStatus.EXACT, UsvmCoverageEvidenceStatus.PARTIAL), hinted)
        assertTrue(mixed.isEmpty())
    }

    @Test
    fun `a completion retires only crossed landmarks and leaves replay eligibility untouched`() {
        val initial = linkedSetOf("covered", "elsewhere")
        val available = linkedSetOf("open")
        val hints = CoverageHints(initialHits = initial)
        val before = hints.active(available)

        hints.completed { sites -> sites.intersect(setOf("covered", "open")) }
        val after = hints.active(available)
        val afterReplay = hints.active(setOf("new"))

        assertEquals(listOf("open", "covered", "elsewhere"), before.toList())
        assertEquals(listOf("open", "elsewhere"), after.toList())
        assertEquals(listOf("new", "elsewhere"), afterReplay.toList())
        assertEquals(setOf("open"), available)
        assertEquals(setOf("covered", "elsewhere"), initial)
    }

    @Test
    fun `a replay goal and a landmark together outrank a path with one crossing`() {
        val fixture = Fixture()
        fixture.hits["first"] = setOf("open")
        fixture.hits["second"] = setOf("open", "covered")
        fixture.routes["open"] = mapOf("first" to 1)

        val before = fixture.selector.peek()
        fixture.hints.completed { it }
        val after = fixture.selector.peek()

        assertEquals("second", before)
        assertEquals("first", after)
        assertEquals(listOf("open", "open"), fixture.choices.map { it.goal })
        assertEquals(listOf(0, 0), fixture.choices.map { it.distance })
        assertTrue(fixture.distanceQueries.isEmpty())
    }

    @Test
    fun `a landmark can guide a fully covered program until completion`() {
        val fixture = Fixture()
        fixture.open.clear()
        fixture.hits["first"] = setOf("covered")

        val before = fixture.selector.peek()
        fixture.hints.completed { it }
        val after = fixture.selector.peek()

        assertEquals("first", before)
        assertEquals("covered", fixture.choices.first().goal)
        assertEquals("second", after)
        assertNull(fixture.choices.last().goal)
        assertFalse(fixture.selector.isEmpty())
    }

    @Test
    fun `nearest site wins and distance ties follow goal then insertion order`() {
        val fixture = Fixture()
        fixture.routes["open"] = mapOf("second" to 3)
        fixture.routes["covered"] = mapOf("first" to 2)

        val nearest = fixture.selector.peek()
        fixture.routes["open"] = mapOf("second" to 2)
        val goalTie = fixture.selector.peek()
        fixture.routes["open"] = mapOf("first" to 2, "second" to 2)
        val stateTie = fixture.selector.peek()

        assertEquals("first", nearest)
        assertEquals("second", goalTie)
        assertEquals("first", stateTie)
        assertEquals(listOf("covered", "open", "open"), fixture.choices.map { it.goal })
        assertEquals(listOf(2, 2, 2), fixture.choices.map { it.distance })
        assertEquals(listOf("first", "second", "first"), fixture.heads)
    }

    @Test
    fun `unranked paths remain selectable and drain does not record fabricated choices`() {
        val fixture = Fixture()
        fixture.selector.add(listOf("third"))

        val fallback = fixture.selector.peek()
        fixture.selector.update(fallback)
        val again = fixture.selector.peek()
        fixture.selector.remove(fallback)
        val drained = fixture.selector.drain().toList()

        assertEquals("third", fallback)
        assertEquals(fallback, again)
        assertEquals(listOf("first", "second"), drained)
        assertEquals(2, fixture.choices.size)
        assertTrue(fixture.choices.all { it.goal == null && it.distance == null })
        assertTrue(fixture.selector.isEmpty())
    }

    @Test
    fun `single state bypasses distance computation and newly added states still compete`() {
        val fixture = Fixture()
        fixture.selector.remove("second")

        val only = fixture.selector.peek()
        val queries = fixture.distanceQueries.toList()
        fixture.selector.add(listOf("new"))
        fixture.routes["open"] = mapOf("new" to 1)
        val closest = fixture.selector.peek()

        assertEquals("first", only)
        assertTrue(queries.isEmpty())
        assertEquals("new", closest)
        assertEquals(listOf("open", "covered"), fixture.distanceQueries)
    }

    private class Fixture {
        val open = linkedSetOf("open")
        val hints = CoverageHints(initialHits = setOf("covered"))
        val hits = mutableMapOf<String, Set<String>>()
        val routes = mutableMapOf<String, Map<String, Int>>()
        val distanceQueries = mutableListOf<String>()
        val choices = mutableListOf<HintChoice<String, String>>()
        val heads = mutableListOf<String>()

        val selector = HintPathSelector<String, String, String>(
            initial = listOf("first", "second"),
            active = { hints.active(open) },
            point = { it },
            crossed = { state, goals -> goals.intersect(hits[state].orEmpty()) },
            distances = { goal ->
                distanceQueries.add(goal)
                routes[goal].orEmpty()
            },
            record = { _, head, choice ->
                heads.add(head)
                choices.add(choice)
            },
        )
    }
}
