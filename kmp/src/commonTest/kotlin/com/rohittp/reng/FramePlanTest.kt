package com.rohittp.reng

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class FramePlanTest {
    @Test
    fun framePlanCopiesInputAndEveryGetterResult() {
        val sticker = Sticker(screenPlacement(), ResourceLocator("sticker"))
        val input = mutableListOf(sticker, sticker)
        val plan = FramePlan(1, camera(), stickers = input)
        input.clear()
        val returned = plan.stickers as MutableList<Sticker>
        returned.clear()
        assertEquals(listOf(sticker, sticker), plan.stickers)
        assertEquals(listOf(sticker, sticker), plan.stickersForCore())
    }

    @Test
    fun framePlanDefaultsAreExact() {
        val plan = FramePlan(0, camera())

        assertEquals(ProjectionMode.MERCATOR, plan.projectionMode)
        assertEquals(true, plan.drawBasemap)
        assertEquals(true, plan.drawLabels)
        assertEquals(emptyList(), plan.stickers)
        assertEquals(emptyList(), plan.models)
        assertEquals(emptyList(), plan.geometries)
        assertEquals(null, plan.bloom)
        assertEquals(null, plan.basemap)
        assertEquals(null, plan.terrainExaggeration)
    }

    /** ADR 0100: a frame's exaggeration is finite and not negative, and it takes part in equality. */
    @Test
    fun terrainExaggerationValidatesAndParticipatesInEquality() {
        for (refused in listOf(-0.5, -Double.MIN_VALUE, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException>("an exaggeration of $refused was accepted") {
                FramePlan(0, camera(), terrainExaggeration = refused)
            }
        }
        assertEquals(0.0, FramePlan(0, camera(), terrainExaggeration = 0.0).terrainExaggeration)
        assertEquals(40.0, FramePlan(0, camera(), terrainExaggeration = 40.0).terrainExaggeration)

        val first = FramePlan(0, camera(), terrainExaggeration = 30.0)
        val equal = FramePlan(0, camera(), terrainExaggeration = 30.0)
        assertEquals(first, equal)
        assertEquals(first.hashCode(), equal.hashCode())
        assertNotEquals(first, FramePlan(0, camera(), terrainExaggeration = 2.5))
        assertNotEquals(first, FramePlan(0, camera()))
    }

    /** ADR 0101: a frame's terrain floor is any finite value, and it takes part in equality. */
    @Test
    fun terrainFloorValidatesAndParticipatesInEquality() {
        for (refused in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException>("a floor of $refused was accepted") {
                FramePlan(0, camera(), terrainFloorMetres = refused)
            }
        }
        assertEquals(null, FramePlan(0, camera()).terrainFloorMetres)
        assertEquals(-120.0, FramePlan(0, camera(), terrainFloorMetres = -120.0).terrainFloorMetres)
        val first = FramePlan(0, camera(), terrainFloorMetres = 0.0)
        assertEquals(first, FramePlan(0, camera(), terrainFloorMetres = 0.0))
        assertEquals(first.hashCode(), FramePlan(0, camera(), terrainFloorMetres = 0.0).hashCode())
        assertNotEquals(first, FramePlan(0, camera(), terrainFloorMetres = -50.0))
        assertNotEquals(first, FramePlan(0, camera()))
    }

    /**
     * `drawLabels` is orthogonal to `drawBasemap`: all four pairings construct, none is refused, and
     * each is a distinct plan. Asserting the four are pairwise **different** rather than "a plan
     * carrying `drawLabels = false` reads back `false`" is deliberate — the read-back holds for a
     * field nothing else looks at.
     *
     * The comparison is an explicit pairwise loop rather than `distinct()`, and that is not a style
     * choice: `distinct()` fills a `HashSet`, which only calls `equals` on entries that already share
     * a bucket, so four distinct hash codes make it keep all four even when `equals` ignores
     * `drawLabels` outright. Measured — the `distinct()` form passed against exactly that mutation.
     */
    @Test
    fun allFourDrawBasemapAndDrawLabelsPairingsAreLegalAndDistinct() {
        val pairings = listOf(false to false, false to true, true to false, true to true)
        val plans = pairings.map { (basemap, labels) ->
            FramePlan(0, camera(), drawBasemap = basemap, drawLabels = labels)
        }

        assertEquals(pairings, plans.map { it.drawBasemap to it.drawLabels })
        for (first in plans.indices) {
            for (second in first + 1 until plans.size) {
                assertNotEquals(
                    plans[first],
                    plans[second],
                    "${pairings[first]} and ${pairings[second]} must not be the same plan",
                )
            }
        }
        // The one pair that differs in drawLabels alone, so hashCode cannot be reading drawBasemap.
        assertNotEquals(plans[2].hashCode(), plans[3].hashCode())
    }

    @Test
    fun framePlanRequiresANonNegativeIndex() {
        assertFailsWith<IllegalArgumentException> { FramePlan(-1, camera()) }
    }

    @Test
    fun bloomParticipatesInEqualityAndHashing() {
        val absent = FramePlan(0, camera())
        val first = FramePlan(0, camera(), bloom = Bloom(intensity = 2f))
        val equal = FramePlan(0, camera(), bloom = Bloom(intensity = 2f))
        val different = FramePlan(0, camera(), bloom = Bloom(intensity = 3f))

        assertNotEquals(absent, first)
        assertEquals(first, equal)
        assertEquals(first.hashCode(), equal.hashCode())
        assertNotEquals(first, different)
        assertNotEquals(first.hashCode(), different.hashCode())
        assertEquals(first.bloom, first.bloomForCore())
    }

    @Test
    fun basemapParticipatesInEqualityHashingAndCoreAccess() {
        val selection = BasemapSelection(
            style = 1,
            blend = BasemapBlend(toStyle = 2, mask = BlendMask.Uniform(amount = 0.5f)),
        )
        val absent = FramePlan(frameIndex = 0, camera = camera())
        val first = FramePlan(frameIndex = 0, camera = camera(), basemap = selection)
        val equal = FramePlan(frameIndex = 0, camera = camera(), basemap = selection)
        val different = FramePlan(
            frameIndex = 0,
            camera = camera(),
            basemap = BasemapSelection(style = 2),
        )

        assertNotEquals(absent, first)
        assertEquals(first, equal)
        assertEquals(first.hashCode(), equal.hashCode())
        assertNotEquals(first, different)
        assertNotEquals(first.hashCode(), different.hashCode())
        assertEquals(selection, first.basemapForCore())
    }

    @Test
    fun basemapValuesValidateEveryFiniteRangeAndDistinctTarget() {
        assertFailsWith<IllegalArgumentException> {
            BasemapSelection(
                style = 1,
                blend = BasemapBlend(toStyle = 1, mask = BlendMask.Uniform(amount = 0.5f)),
            )
        }
        listOf(Float.NaN, Float.POSITIVE_INFINITY, -0.01f, 1.01f).forEach { amount ->
            assertFailsWith<IllegalArgumentException> { BlendMask.Uniform(amount = amount) }
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Radial(centreX = Float.NaN, centreY = 0f, radius = 0f, feather = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Radial(centreX = 0f, centreY = Float.NEGATIVE_INFINITY, radius = 0f, feather = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Radial(centreX = 0f, centreY = 0f, radius = -0.01f, feather = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Radial(centreX = 0f, centreY = 0f, radius = 0f, feather = -0.01f)
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Linear(angleRadians = Float.NaN, position = 0.5f, feather = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Linear(angleRadians = 0f, position = 1.01f, feather = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            BlendMask.Linear(angleRadians = 0f, position = 0.5f, feather = -0.01f)
        }
        assertEquals(0f, BlendMask.Uniform(amount = -0.0f).amount)
    }

    @Test
    fun framePlanPreservesDuplicatesAndOrderAcrossAllDrawnThingLists() {
        val sticker = Sticker(screenPlacement(), ResourceLocator("sticker"))
        val model = Model(screenPlacement(), ResourceLocator("model"))
        val geometry = Geometry(
            Vector3(1.0, 2.0, 3.0),
            Vector3(0.0, 3.0, 4.0),
            ShaderPair("vertex", "fragment"),
        )
        val plan = FramePlan(
            1,
            camera(),
            stickers = listOf(sticker, sticker),
            models = listOf(model, model),
            geometries = listOf(geometry, geometry),
        )

        assertEquals(listOf(sticker, sticker), plan.stickers)
        assertEquals(listOf(model, model), plan.models)
        assertEquals(listOf(geometry, geometry), plan.geometries)
        assertEquals(listOf(model, model), plan.modelsForCore())
        assertEquals(listOf(geometry, geometry), plan.geometriesForCore())
    }

    @Test
    fun framePlanCopiesEveryListResultIncludingEmptyAndSingleton() {
        val sticker = Sticker(screenPlacement(), ResourceLocator("sticker"))
        val model = Model(screenPlacement(), ResourceLocator("model"))
        val geometry = Geometry(
            Vector3(1.0, 2.0, 3.0),
            Vector3(0.0, 3.0, 4.0),
            ShaderPair("vertex", "fragment"),
        )

        val empty = FramePlan(1, camera())
        val singleton = FramePlan(
            2,
            camera(),
            stickers = listOf(sticker),
            models = listOf(model),
            geometries = listOf(geometry),
        )

        assertGetterIsIndependent(emptyList<Sticker>(), empty.stickers) { empty.stickers }
        assertGetterIsIndependent(listOf(sticker), singleton.stickers) { singleton.stickers }
        assertGetterIsIndependent(emptyList<Model>(), empty.models) { empty.models }
        assertGetterIsIndependent(listOf(model), singleton.models) { singleton.models }
        assertGetterIsIndependent(emptyList<Geometry>(), empty.geometries) { empty.geometries }
        assertGetterIsIndependent(listOf(geometry), singleton.geometries) { singleton.geometries }
    }

    /**
     * The core accessors are RenG's own reads and hand out the snapshot itself, uncopied: the same
     * instance on every call, equal to what the public getter copies, which stays a fresh list each time.
     */
    @Test
    fun theCoreAccessorsReturnTheSnapshotWhileThePublicGettersStillCopy() {
        val sticker = Sticker(screenPlacement(), ResourceLocator("sticker"))
        val model = Model(screenPlacement(), ResourceLocator("model"))
        val geometry = Geometry(
            Vector3(1.0, 2.0, 3.0),
            Vector3(0.0, 3.0, 4.0),
            ShaderPair("vertex", "fragment"),
        )
        val plan = FramePlan(
            frameIndex = 1,
            camera = camera(),
            stickers = listOf(sticker),
            models = listOf(model),
            geometries = listOf(geometry),
        )

        assertSame(plan.stickersForCore(), plan.stickersForCore())
        assertSame(plan.modelsForCore(), plan.modelsForCore())
        assertSame(plan.geometriesForCore(), plan.geometriesForCore())
        assertEquals(plan.stickers, plan.stickersForCore())
        assertEquals(plan.models, plan.modelsForCore())
        assertEquals(plan.geometries, plan.geometriesForCore())
        assertNotSame(plan.stickers, plan.stickersForCore())
        assertNotSame(plan.stickers, plan.stickers)
        assertNotSame(plan.models, plan.models)
        assertNotSame(plan.geometries, plan.geometries)
    }

    @Test
    fun framePlanSnapshotsKeepEqualityAndHashStableAfterMutation() {
        val sticker = Sticker(screenPlacement(), ResourceLocator("sticker"))
        val model = Model(screenPlacement(), ResourceLocator("model"))
        val geometry = Geometry(
            Vector3(1.0, 2.0, 3.0),
            Vector3(0.0, 3.0, 4.0),
            ShaderPair("vertex", "fragment"),
        )
        val stickers = mutableListOf(sticker)
        val models = mutableListOf(model)
        val geometries = mutableListOf(geometry)
        val plan = FramePlan(1, camera(), stickers = stickers, models = models, geometries = geometries)
        val equal = FramePlan(
            1,
            camera(),
            stickers = listOf(sticker),
            models = listOf(model),
            geometries = listOf(geometry),
        )
        val hashCode = plan.hashCode()

        stickers.clear()
        models.clear()
        geometries.clear()
        (plan.stickers as MutableList<Sticker>).clear()
        (plan.models as MutableList<Model>).clear()
        (plan.geometries as MutableList<Geometry>).clear()

        assertEquals(equal, plan)
        assertEquals(hashCode, plan.hashCode())
        assertEquals(listOf(sticker), plan.stickersForCore())
        assertEquals(listOf(model), plan.modelsForCore())
        assertEquals(listOf(geometry), plan.geometriesForCore())
    }

    private fun <T> assertGetterIsIndependent(
        contents: List<T>,
        first: List<T>,
        readAgain: () -> List<T>,
    ) {
        (first as MutableList<T>).clear()
        val second = readAgain()

        assertEquals(contents, second)
        assertNotSame(first, second)
    }

    private fun camera(): Camera = Camera(0.0, 0.0, 0.0, 0.0, 0.0)

    private fun screenPlacement(): Placement =
        Placement(
            AnchoringMode.SCREEN,
            Vector3(0.0, 0.0, 0.0),
            AnchoringMode.SCREEN,
            Vector3(0.0, 0.0, 0.0),
            AnchoringMode.SCREEN,
            1.0,
        )
}
