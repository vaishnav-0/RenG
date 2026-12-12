package com.rohittp.reng.internal.planning

import com.rohittp.reng.AnchoringMode
import com.rohittp.reng.Backdrop
import com.rohittp.reng.Camera
import com.rohittp.reng.DiagnosticCode
import com.rohittp.reng.DiagnosticSeverity
import com.rohittp.reng.FramePlan
import com.rohittp.reng.Geometry
import com.rohittp.reng.Line3D
import com.rohittp.reng.Model
import com.rohittp.reng.OutputPixelSize
import com.rohittp.reng.PipelineStage
import com.rohittp.reng.Placement
import com.rohittp.reng.ProjectionMode
import com.rohittp.reng.RenGErrorCode
import com.rohittp.reng.ResourceClass
import com.rohittp.reng.ResourceKind
import com.rohittp.reng.ResourceLimits
import com.rohittp.reng.ResourceLocator
import com.rohittp.reng.ShaderPair
import com.rohittp.reng.ShaderValue
import com.rohittp.reng.GroundRectangle
import com.rohittp.reng.Sticker
import com.rohittp.reng.StickerShader
import com.rohittp.reng.Vector3
import com.rohittp.reng.internal.identity.PureKotlinSha256
import com.rohittp.reng.internal.identity.ResourceKeyDeriver
import com.rohittp.reng.internal.maximumBytesFor
import com.rohittp.reng.internal.projection.ResolvedGlobeCamera
import com.rohittp.reng.internal.resource.RentilePrivateKey
import com.rohittp.reng.internal.resource.RentilePrivateKeyResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FramePlanningCoreTest {
    /**
     * **Cycle G task 10 turned this case inside out.** It used to assert that a `GLOBE` plan was
     * refused with `UNSUPPORTED_PROJECTION_MODE` before spatial planning and before any resource
     * route; the globe is implemented now, so what it asserts instead is that a `GLOBE` plan reaches
     * the *globe* planner and fails or succeeds on that planner's own terms.
     *
     * Three inputs, each pinning something a wrong dispatch would break:
     *
     * - an **invalid camera** must fail with the shared `camera.unwrappedLongitude` diagnostic and route
     *   nothing, which is what proves `planGlobeSpatial` runs before `staticResourceTraversal` — the
     *   ordering guarantee the old refusal was standing in for. (It was a camera at latitude 90 until
     *   ADR 0103 let a globe camera look at the pole; a world copy past 16384 is invalid in both modes);
     * - the **same invalid camera under `MERCATOR`** must fail identically, so the two planners agree
     *   about the domain they share;
     * - a **valid globe camera with a tile budget of one** must fail `RESOURCE_LIMIT_EXCEEDED` at
     *   `basemap.tileInstances`. This is the case the old assertion could not have: it can only be
     *   reached by actually selecting globe tiles, so it fails if `plan()` still refuses `GLOBE`, if
     *   it dispatches a globe plan to the Mercator planner's footprint, or if the budget stops being
     *   checked.
     */
    @Test
    fun globeProjectionModeReachesTheGlobePlannerRatherThanBeingRefused() {
        val resolver = RecordingPrivateKeyResolver()
        val planningCore = planningCore(resolver)
        val globeWithInvalidCamera = framePlan(
            projectionMode = ProjectionMode.GLOBE,
            camera = Camera(0.0, 16385.0 * 360.0, 0.0, 0.0, 0.0),
            stickers = listOf(sticker("globe-sticker")),
        )

        val globeOutcome = planningCore.plan(
            request(plan = globeWithInvalidCamera, basemapStyle = ResourceLocator("style-document")),
        )

        assertFailure(globeOutcome, RenGErrorCode.INVALID_VALUE, "camera.unwrappedLongitude")
        assertEquals(emptyList(), resolver.calls)

        val mercatorOutcome = planningCore.plan(
            request(
                plan = framePlan(
                    camera = Camera(0.0, 16385.0 * 360.0, 0.0, 0.0, 0.0),
                    stickers = listOf(sticker("globe-sticker")),
                ),
                basemapStyle = ResourceLocator("style-document"),
            ),
        )
        assertFailure(mercatorOutcome, RenGErrorCode.INVALID_VALUE, "camera.unwrappedLongitude")

        // Zoom 4 rather than the plan's default 0, because a globe has no world copies: at zoom 0
        // the whole planet is the single LOD-0 tile and a budget of one admits it, where the same
        // camera under Mercator selects several copies of it and is over budget. The zoom is what
        // makes this case about the budget instead of about the projection.
        val globeOverBudget = planningCore.plan(
            request(
                plan = framePlan(
                    projectionMode = ProjectionMode.GLOBE,
                    camera = Camera(0.0, 0.0, 4.0, 0.0, 0.0),
                ),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
                maximumBasemapTileInstances = 1,
            ),
        )
        assertFailure(globeOverBudget, RenGErrorCode.RESOURCE_LIMIT_EXCEEDED, "basemapTileInstances")
        assertEquals(emptyList(), resolver.calls)

        val globeSuccess = assertIs<FramePlanningOutcome.Success>(
            planningCore.plan(
                request(
                    plan = framePlan(projectionMode = ProjectionMode.GLOBE, frameIndex = 77L),
                    basemapStyle = ResourceLocator("style-document"),
                ),
            ),
        )
        assertIs<ResolvedGlobeCamera>(
            globeSuccess.planned.spatialPlan.camera,
            "a GLOBE plan must carry the camera the globe resolver produced",
        )
        assertTrue(
            assertNotNull(globeSuccess.planned.spatialPlan.tileSelection).instances.isNotEmpty(),
            "a GLOBE plan with a style configured must select tiles to draw",
        )
    }

    /**
     * ADR 0099's amendment, at the planning boundary: a globe plans a line over the pole, and Mercator
     * refuses the same line as a [FramePlanningOutcome.Failure] naming `line.latitude`. Before the line
     * fields were allowlisted at `FRAME_PLANNING`, building that failure's diagnostic threw an
     * `IllegalArgumentException` ("fieldName is not valid at this pipeline stage") instead.
     */
    @Test
    fun aGlobePlansALineOverThePoleAndMercatorRefusesItUnderTheLinesField() {
        val planningCore = planningCore(RecordingPrivateKeyResolver())
        val overThePole = Line3D(
            points = listOf(Vector3(70.0, 0.0, 0.0), Vector3(90.0, 0.0, 0.0), Vector3(70.0, 180.0, 0.0)),
            fragmentSource = "#version 300 es\nprecision highp float;\nout vec4 c;\nvoid main() { c = vec4(1.0); }\n",
        )
        fun plan(mode: ProjectionMode) = FramePlan(
            frameIndex = 1L,
            camera = Camera(60.0, 0.0, 2.0, 0.0, 0.0),
            projectionMode = mode,
            drawBasemap = false,
            drawLabels = false,
            lines = listOf(overThePole),
        )
        assertIs<FramePlanningOutcome.Success>(planningCore.plan(request(plan = plan(ProjectionMode.GLOBE))))
        assertFailure(
            planningCore.plan(request(plan = plan(ProjectionMode.MERCATOR))),
            RenGErrorCode.INVALID_VALUE,
            "line.latitude",
        )
    }

    /**
     * ADR 0103, at the planning boundary: a globe camera may look at a pole and a map-anchored sticker or
     * model may stand past Mercator's limit, while Mercator keeps refusing both -- the camera under
     * `camera.latitude`, a map position under `mapPosition.latitude` -- and a globe still refuses a
     * position off the sphere.
     */
    @Test
    fun aGlobeCameraLooksAtThePoleAndCarriesMapPositionsThereWhileMercatorRefusesBoth() {
        val planningCore = planningCore(RecordingPrivateKeyResolver())
        fun polarPlacement(latitude: Double) = Placement(
            positionMode = AnchoringMode.MAP,
            position = Vector3(latitude, 20.0, 0.0),
            rotationMode = AnchoringMode.MAP,
            rotation = Vector3(0.0, 0.0, 0.0),
            scaleMode = AnchoringMode.MAP,
            scale = 1.0,
        )
        fun plan(mode: ProjectionMode, cameraLatitude: Double, positionLatitude: Double) = framePlan(
            projectionMode = mode,
            camera = Camera(cameraLatitude, 0.0, 3.0, 90.0, 0.0),
            drawBasemap = false,
            drawLabels = false,
            stickers = listOf(Sticker(polarPlacement(positionLatitude), ResourceLocator("polar-sticker"))),
            models = listOf(Model(placement = polarPlacement(positionLatitude), glb = ResourceLocator("polar.glb"))),
        )

        for (cameraLatitude in listOf(90.0, -88.0, -90.0)) {
            val planned = planSuccess(
                planningCore,
                request(plan = plan(ProjectionMode.GLOBE, cameraLatitude, 89.0)),
            )
            assertIs<ResolvedGlobeCamera>(planned.spatialPlan.camera)
            assertEquals(2, planned.spatialPlan.mapEntries.size)
        }
        assertFailure(
            planningCore.plan(request(plan = plan(ProjectionMode.MERCATOR, 90.0, 0.0))),
            RenGErrorCode.INVALID_VALUE,
            "camera.latitude",
        )
        assertFailure(
            planningCore.plan(request(plan = plan(ProjectionMode.MERCATOR, 0.0, 89.0))),
            RenGErrorCode.INVALID_VALUE,
            "mapPosition.latitude",
        )
        assertFailure(
            planningCore.plan(request(plan = plan(ProjectionMode.GLOBE, 0.0, 90.5))),
            RenGErrorCode.INVALID_VALUE,
            "mapPosition.latitude",
        )
    }

    // ADR 0029, load-bearing at the full FramePlanningCore level: a check that fires after the
    // private key resolver -- the closest thing to "the transport has already been called" this
    // pure core exposes -- has already run would honour the letter of "before acquisition or
    // drawing" and not the decision. planMercatorSpatial's failure short-circuits plan() before
    // staticResourceTraversal ever runs, so the resolver must see zero calls, exactly like the
    // invalid-camera arm of the sibling GLOBE case above.
    @Test
    fun screenPositionedModelIsRefusedBeforeAnyResourceRoute() {
        val resolver = RecordingPrivateKeyResolver()
        val planningCore = planningCore(resolver)
        val screenModel = Model(placement = screenPlacement(), glb = ResourceLocator("screen-model.glb"))

        val outcome = planningCore.plan(
            request(
                plan = framePlan(models = listOf(screenModel)),
                basemapStyle = ResourceLocator("style-document"),
            ),
        )

        assertFailure(outcome, RenGErrorCode.UNSUPPORTED_ANCHORING_MODE, "placement.positionMode")
        assertEquals(emptyList(), resolver.calls)
    }

    @Test
    fun cameraLatitudeIsValidatedBeforeItsUnwrappedLongitudeCopy() {
        val resolver = RecordingPrivateKeyResolver()
        val planningCore = planningCore(resolver)

        val latitudeAndCopy = planningCore.plan(
            request(plan = framePlan(camera = Camera(90.0, 16385.0 * 360.0, 0.0, 0.0, 0.0))),
        )
        val copyOnly = planningCore.plan(
            request(plan = framePlan(camera = Camera(0.0, 16385.0 * 360.0, 0.0, 0.0, 0.0))),
        )

        assertFailure(latitudeAndCopy, RenGErrorCode.INVALID_VALUE, "camera.latitude")
        assertFailure(copyOnly, RenGErrorCode.INVALID_VALUE, "camera.unwrappedLongitude")
        assertEquals(emptyList(), resolver.calls)
    }

    @Test
    fun shaderProfileValidationFailsAtThePlanningBarrierBeforeAnyResourceRoute() {
        val resolver = RecordingPrivateKeyResolver()
        val planningCore = planningCore(resolver)

        val outcome = planningCore.plan(
            request(
                plan = framePlan(
                    stickers = listOf(sticker("barrier-sticker")),
                    geometries = listOf(
                        geometry(
                            topLeft = Vector3(20.0, 0.0, 0.0),
                            bottomRight = Vector3(10.0, 1.0, 0.0),
                            shaderPair = ShaderPair("missing directive", validShader("fragment")),
                        ),
                    ),
                ),
                basemapStyle = ResourceLocator("style-document"),
            ),
        )

        assertFailure(outcome, RenGErrorCode.INVALID_VALUE, "shaderPair")
        assertEquals(emptyList(), resolver.calls)
    }

    /**
     * ADR 0087: a sticker program that is not a Shader Profile, or that carries an `#extension` the
     * preamble would land in front of, fails at the planning barrier in both projections, naming the
     * sticker's own field.
     */
    @Test
    fun aStickerProgramThatIsNotAShaderProfileOrCarriesAnExtensionFailsAtThePlanningBarrier() {
        val refused = listOf(
            "missing directive",
            "#version 300 es\n#extension GL_EXT_shader_framebuffer_fetch : require\nvoid main() {}\n",
            "#version 300 es\n  #  extension GL_OES_standard_derivatives : enable\nvoid main() {}\n",
        )
        for (projectionMode in ProjectionMode.entries) {
            for (source in refused) {
                val resolver = RecordingPrivateKeyResolver()
                val outcome = planningCore(resolver).plan(
                    request(
                        plan = framePlan(
                            projectionMode = projectionMode,
                            stickers = listOf(
                                Sticker(screenPlacement(), ResourceLocator("s"), shader = StickerShader(source)),
                            ),
                        ),
                        basemapStyle = ResourceLocator("style-document"),
                    ),
                )
                assertFailure(outcome, RenGErrorCode.INVALID_VALUE, "sticker.shader.fragmentSource")
                assertEquals(emptyList(), resolver.calls)
            }
        }
    }

    /**
     * ADR 0087: a ground rectangle a Mercator camera cannot carry does not fail the frame in either
     * projection; the sticker draws without ground and the draw reports it.
     */
    @Test
    fun aStickerGroundRectangleBeyondMercatorsLatitudePlansInBothProjections() {
        for (projectionMode in ProjectionMode.entries) {
            planSuccess(
                planningCore(RecordingPrivateKeyResolver()),
                request(
                    plan = framePlan(
                        projectionMode = projectionMode,
                        drawBasemap = false,
                        drawLabels = false,
                        stickers = listOf(
                            Sticker(
                                screenPlacement(),
                                ResourceLocator("s"),
                                shader = StickerShader(
                                    validShader("sticker"),
                                    ground = GroundRectangle(Vector3(89.0, 0.0, 0.0), Vector3(80.0, 1.0, 0.0)),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }
    }

    /**
     * ADR 0087: a sticker program's textures traverse under MODEL_TEXTURE in name order, right after
     * that sticker's image -- and every sticker image still traverses once, in order, so pairing the
     * images back to stickers by position after filtering to STICKER_IMAGE still holds.
     */
    @Test
    fun stickerProgramTexturesAreTraversedSortedByNameRightAfterTheirSticker() {
        val limits = ResourceLimits(maximumModelTextureBytes = 8_192L)
        val planned = planSuccess(
            planningCore(RecordingPrivateKeyResolver()),
            request(
                plan = framePlan(
                    drawBasemap = false,
                    drawLabels = false,
                    stickers = listOf(
                        Sticker(
                            screenPlacement(),
                            ResourceLocator("sticker-one"),
                            shader = StickerShader(
                                validShader("sticker"),
                                textures = mapOf(
                                    "uZeta" to ResourceLocator("zeta-texture"),
                                    "uAlpha" to ResourceLocator("alpha-texture"),
                                ),
                            ),
                        ),
                        sticker("sticker-two"),
                    ),
                ),
                resourceLimits = limits,
            ),
        )

        assertEquals(
            listOf(
                expectedExternal("sticker-one", ResourceClass.STICKER_IMAGE, limits),
                expectedExternal("alpha-texture", ResourceClass.MODEL_TEXTURE, limits),
                expectedExternal("zeta-texture", ResourceClass.MODEL_TEXTURE, limits),
                expectedExternal("sticker-two", ResourceClass.STICKER_IMAGE, limits),
            ),
            planned.staticResourceTraversal,
        )
    }

    @Test
    fun everySuccessfulMercatorPlanRecordsItsLodObservation() {
        val resolver = RecordingPrivateKeyResolver()
        val planningCore = planningCore(resolver)

        val hysteresisWithoutBasemap = planSuccess(
            planningCore,
            request(
                // Neither switch, so the one-instance budget below is never asked to hold: since task
                // 8b `drawLabels` alone selects tiles, and 1024x1024 at LOD 4 is far past one instance.
                plan = framePlan(
                    camera = Camera(0.0, 0.0, 3.8, 0.0, 0.0),
                    drawBasemap = false,
                    drawLabels = false,
                ),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
                maximumBasemapTileInstances = 1,
                previousSelectedLod = 2,
            ),
        )
        val withoutHistory = planSuccess(
            planningCore,
            request(plan = framePlan(camera = Camera(0.0, 0.0, 3.4, 0.0, 0.0), drawBasemap = false)),
        )
        val hysteresisWithBasemap = planSuccess(
            planningCore,
            request(
                plan = framePlan(camera = Camera(0.0, 0.0, 3.8, 0.0, 0.0), frameIndex = 7L),
                outputPixelSize = OutputPixelSize(1, 1),
                basemapStyle = ResourceLocator("style-document"),
                maximumBasemapTileInstances = 4096,
                previousSelectedLod = 2,
            ),
        )

        val heldAboveItsHistorylessSelection = planSuccess(
            planningCore,
            request(
                plan = framePlan(
                    frameIndex = 3L,
                    camera = Camera(0.0, 0.0, 2.4, 0.0, 0.0),
                    drawBasemap = false,
                ),
                previousSelectedLod = 3,
            ),
        )
        val sameZoomWithoutHistory = planSuccess(
            planningCore,
            request(
                plan = framePlan(
                    frameIndex = 4L,
                    camera = Camera(0.0, 0.0, 2.4, 0.0, 0.0),
                    drawBasemap = false,
                ),
            ),
        )

        assertEquals(4, hysteresisWithoutBasemap.spatialPlan.lodObservation.selectedLod)
        assertEquals(3, withoutHistory.spatialPlan.lodObservation.selectedLod)
        assertEquals(4, hysteresisWithBasemap.spatialPlan.lodObservation.selectedLod)
        assertNotNull(hysteresisWithBasemap.spatialPlan.tileSelection)
        assertEquals(3, heldAboveItsHistorylessSelection.spatialPlan.lodObservation.selectedLod)
        assertEquals(2, sameZoomWithoutHistory.spatialPlan.lodObservation.selectedLod)
    }

    @Test
    fun framePlanningRequestRejectsAnUnusableTileBudgetOrLodHistory() {
        assertFailsWith<IllegalArgumentException> {
            request(plan = framePlan(), maximumBasemapTileInstances = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            request(plan = framePlan(), maximumBasemapTileInstances = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            request(plan = framePlan(), previousSelectedLod = 23)
        }
        assertFailsWith<IllegalArgumentException> {
            request(plan = framePlan(), previousSelectedLod = -1)
        }
        assertEquals(0, request(plan = framePlan(), previousSelectedLod = 0).previousSelectedLod)
        assertEquals(22, request(plan = framePlan(), previousSelectedLod = 22).previousSelectedLod)
    }

    @Test
    fun suppressedBasemapPlansNoFootprintTileBudgetOrStyleRoute() {
        val configuredStyle = ResourceLocator("style-document")
        // (drawBasemap, drawLabels, basemapStyle). Since E-labels task 8b the style route and the tile
        // selection are suppressed only when *neither* switch is set or no style is configured, so the
        // first case turns both switches off; the two unconfigured cases leave `drawLabels` true to
        // show that an absent style suppresses them on its own, whatever the plan asks to draw.
        val cases = listOf(
            Triple(false, false, configuredStyle),
            Triple(true, true, null),
            Triple(false, true, null),
        )

        for ((drawBasemap, drawLabels, basemapStyle) in cases) {
            val resolver = RecordingPrivateKeyResolver()
            val planned = planSuccess(
                planningCore(resolver),
                request(
                    plan = framePlan(
                        camera = Camera(0.0, 0.0, 3.8, 0.0, 0.0),
                        drawBasemap = drawBasemap,
                        drawLabels = drawLabels,
                        stickers = listOf(sticker("suppressed-sticker")),
                    ),
                    outputPixelSize = OutputPixelSize(1024, 1024),
                    basemapStyle = basemapStyle,
                    maximumBasemapTileInstances = 1,
                    previousSelectedLod = 2,
                ),
            )

            assertNull(planned.spatialPlan.footprint)
            assertNull(planned.spatialPlan.tileSelection)
            assertEquals(4, planned.spatialPlan.lodObservation.selectedLod)
            assertEquals(
                listOf(expectedExternal("suppressed-sticker", ResourceClass.STICKER_IMAGE)),
                planned.staticResourceTraversal,
            )
            assertEquals(
                listOf(ResourceLocator("suppressed-sticker") to ResourceClass.STICKER_IMAGE),
                resolver.calls,
            )
        }
    }

    /**
     * E-labels task 8b, at the traversal. Labels come *from* the style, so the style route is led by
     * either draw switch — a `drawBasemap = false, drawLabels = true` frame that traverses no style has
     * nothing to plan labels out of, and E7 declares that pairing legal.
     *
     * **Both flags equal proves nothing here.** `true/true` traverses the style today and `false/false`
     * traverses none today; only the two mixed pairings separate the split guard from the unsplit one,
     * so both are asserted, and `true/false` is asserted to produce byte-for-byte the traversal
     * [activeBasemapPlansItsExactTileBudgetAndLeadsTraversalWithTheStyle] already pins for `true/true`.
     *
     * The tile selection is asserted alongside the traversal in the same plan rather than in a separate
     * case, because [PlannedFrameCore] requires a traversed style to come with one: splitting only one
     * of the two guards does not produce a half-working frame, it produces an `IllegalArgumentException`
     * out of the planner — which this test would then report as a failure rather than as a pass.
     */
    @Test
    fun eitherDrawSwitchLeadsTheTraversalWithTheStyleAndOnlyNeitherOmitsIt() {
        val style = ResourceLocator("style-document")
        val expectedTraversal = listOf(
            expectedExternal("style-document", ResourceClass.BASEMAP_STYLE),
            expectedExternal("labels-sticker", ResourceClass.STICKER_IMAGE),
        )

        fun plannedFor(drawBasemap: Boolean, drawLabels: Boolean): PlannedFrameCore = planSuccess(
            planningCore(RecordingPrivateKeyResolver()),
            request(
                plan = framePlan(
                    camera = Camera(0.0, 0.0, 3.8, 0.0, 0.0),
                    drawBasemap = drawBasemap,
                    drawLabels = drawLabels,
                    stickers = listOf(sticker("labels-sticker")),
                ),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = style,
                maximumBasemapTileInstances = 512,
            ),
        )

        val basemapOnly = plannedFor(drawBasemap = true, drawLabels = false)
        val labelsOnly = plannedFor(drawBasemap = false, drawLabels = true)
        val neither = plannedFor(drawBasemap = false, drawLabels = false)

        assertEquals(
            expectedTraversal,
            basemapOnly.staticResourceTraversal,
            "drawLabels = false must not take the style away from a frame that draws the basemap",
        )
        assertNotNull(basemapOnly.spatialPlan.tileSelection)

        assertEquals(
            expectedTraversal,
            labelsOnly.staticResourceTraversal,
            "labels alone must still acquire the style, because the labels are in it",
        )
        assertNotNull(
            labelsOnly.spatialPlan.tileSelection,
            "and still select the tiles the label handover is given",
        )

        assertEquals(
            listOf(expectedExternal("labels-sticker", ResourceClass.STICKER_IMAGE)),
            neither.staticResourceTraversal,
            "a frame that asks for neither must acquire no style at all",
        )
        assertNull(neither.spatialPlan.tileSelection)
    }

    @Test
    fun activeBasemapPlansItsExactTileBudgetAndLeadsTraversalWithTheStyle() {
        val limits = ResourceLimits(maximumBasemapStyleBytes = 4_096L, maximumStickerImageBytes = 8_192L)
        val resolver = RecordingPrivateKeyResolver()
        val planned = planSuccess(
            planningCore(resolver),
            request(
                plan = framePlan(stickers = listOf(sticker("active-sticker"))),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
                resourceLimits = limits,
                maximumBasemapTileInstances = 3,
            ),
        )

        assertNotNull(planned.spatialPlan.footprint)
        val tileSelection = assertNotNull(planned.spatialPlan.tileSelection)
        assertEquals(3, tileSelection.instances.size)
        assertEquals(
            listOf(
                expectedExternal("style-document", ResourceClass.BASEMAP_STYLE, limits),
                expectedExternal("active-sticker", ResourceClass.STICKER_IMAGE, limits),
            ),
            planned.staticResourceTraversal,
        )
        val styleReference =
            assertIs<StaticResourceReference.External>(planned.staticResourceTraversal.first())
        assertEquals(4_096L, styleReference.maximumResponseBytes)
        assertEquals(ResourceClass.BASEMAP_STYLE, styleReference.resourceClass)

        val budgetResolver = RecordingPrivateKeyResolver()
        val overBudget = planningCore(budgetResolver).plan(
            request(
                plan = framePlan(stickers = listOf(sticker("active-sticker"))),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
                resourceLimits = limits,
                maximumBasemapTileInstances = 2,
            ),
        )

        val failure = assertFailure(overBudget, RenGErrorCode.RESOURCE_LIMIT_EXCEEDED, "basemapTileInstances")
        val diagnostic = assertNotNull(failure.failure.diagnostic)
        assertEquals(2L, diagnostic.limit)
        assertEquals(3L, diagnostic.actual)
        assertEquals(emptyList(), budgetResolver.calls)
    }

    @Test
    fun staticDirectTraversalKeepsStyleStickerModelGeometryOrderWithInputDuplicates() {
        val limits = ResourceLimits(
            maximumBasemapStyleBytes = 1_024L,
            maximumStickerImageBytes = 2_048L,
            maximumModelGlbBytes = 4_096L,
            maximumModelTextureBytes = 8_192L,
        )
        val texturedModel = model("model-glb", "model-texture")
        val untexturedModel = model("second-model-glb")
        val sharedShaderPair = shaderPair("shared")
        val resolver = RecordingPrivateKeyResolver()
        val planned = planSuccess(
            planningCore(resolver),
            request(
                plan = framePlan(
                    stickers = listOf(sticker("sticker-one"), sticker("sticker-two"), sticker("sticker-one")),
                    models = listOf(texturedModel, untexturedModel, texturedModel),
                    geometries = listOf(
                        geometry(Vector3(20.0, 0.0, 0.0), Vector3(10.0, 1.0, 0.0), sharedShaderPair),
                        geometry(Vector3(5.0, 2.0, 0.0), Vector3(-5.0, 3.0, 0.0), shaderPair("second")),
                        geometry(Vector3(4.0, 4.0, 0.0), Vector3(-6.0, 5.0, 0.0), sharedShaderPair),
                    ),
                ),
                basemapStyle = ResourceLocator("style-document"),
                resourceLimits = limits,
            ),
        )

        assertEquals(
            listOf(
                expectedExternal("style-document", ResourceClass.BASEMAP_STYLE, limits),
                expectedExternal("sticker-one", ResourceClass.STICKER_IMAGE, limits),
                expectedExternal("sticker-two", ResourceClass.STICKER_IMAGE, limits),
                expectedExternal("sticker-one", ResourceClass.STICKER_IMAGE, limits),
                expectedExternal("model-glb", ResourceClass.MODEL_GLB, limits),
                expectedExternal("model-texture", ResourceClass.MODEL_TEXTURE, limits),
                expectedExternal("second-model-glb", ResourceClass.MODEL_GLB, limits),
                expectedExternal("model-glb", ResourceClass.MODEL_GLB, limits),
                expectedExternal("model-texture", ResourceClass.MODEL_TEXTURE, limits),
                expectedGeometryProgram(sharedShaderPair),
                expectedGeometryProgram(shaderPair("second")),
                expectedGeometryProgram(sharedShaderPair),
            ),
            planned.staticResourceTraversal,
        )
    }

    @Test
    fun geometryConsumerTexturesAreTraversedSortedByNameRightAfterTheirGeometryProgram() {
        // Cycle F-1 Task 9b, item 4's first half: a Geometry's consumer textures must be traversed
        // during planning exactly like a sticker's image or a model's texture override, so a
        // consumer supplying one is not met with silence.
        val limits = ResourceLimits(maximumModelTextureBytes = 8_192L)
        val resolver = RecordingPrivateKeyResolver()
        val planned = planSuccess(
            planningCore(resolver),
            request(
                plan = framePlan(
                    geometries = listOf(
                        geometry(
                            Vector3(20.0, 0.0, 0.0),
                            Vector3(10.0, 1.0, 0.0),
                            shaderPair("textured"),
                            textures = linkedMapOf(
                                "uMaskB" to ResourceLocator("mask-b"),
                                "uMaskA" to ResourceLocator("mask-a"),
                            ),
                        ),
                    ),
                ),
                resourceLimits = limits,
            ),
        )

        assertEquals(
            listOf(
                expectedGeometryProgram(shaderPair("textured")),
                // Sorted by uniform name (uMaskA, uMaskB), regardless of map insertion order.
                expectedExternal("mask-a", ResourceClass.MODEL_TEXTURE, limits),
                expectedExternal("mask-b", ResourceClass.MODEL_TEXTURE, limits),
            ),
            planned.staticResourceTraversal,
        )
    }

    @Test
    fun privateKeyResolverRunsOncePerDistinctExternalRouteAndNeverForGeometryPrograms() {
        val sharedLocator = "shared-locator"
        val resolver = RecordingPrivateKeyResolver()
        val planned = planSuccess(
            planningCore(resolver),
            request(
                plan = framePlan(
                    stickers = listOf(sticker(sharedLocator), sticker(sharedLocator), sticker("other-sticker")),
                    models = listOf(model("model-glb", sharedLocator), model("model-glb", sharedLocator)),
                    geometries = listOf(
                        geometry(Vector3(20.0, 0.0, 0.0), Vector3(10.0, 1.0, 0.0), shaderPair("vertex-only")),
                    ),
                ),
                basemapStyle = ResourceLocator("style-document"),
            ),
        )

        assertEquals(
            listOf(
                ResourceLocator("style-document") to ResourceClass.BASEMAP_STYLE,
                ResourceLocator(sharedLocator) to ResourceClass.STICKER_IMAGE,
                ResourceLocator("other-sticker") to ResourceClass.STICKER_IMAGE,
                ResourceLocator("model-glb") to ResourceClass.MODEL_GLB,
                ResourceLocator(sharedLocator) to ResourceClass.MODEL_TEXTURE,
            ),
            resolver.calls,
        )

        val externals = planned.staticResourceTraversal.filterIsInstance<StaticResourceReference.External>()
        val stickerKeys = externals
            .filter { it.locator == ResourceLocator(sharedLocator) && it.resourceClass == ResourceClass.STICKER_IMAGE }
            .map { it.privateRentileKey }
        assertEquals(2, stickerKeys.size)
        assertEquals(stickerKeys[0], stickerKeys[1])
        assertNotEquals(
            RentilePrivateKey(privateKeyToken(sharedLocator, ResourceClass.MODEL_TEXTURE)),
            stickerKeys[0],
        )

        val geometryPrograms =
            planned.staticResourceTraversal.filterIsInstance<StaticResourceReference.GeometryProgram>()
        assertEquals(1, geometryPrograms.size)
        assertNull(geometryPrograms.single().rawKey)
        assertEquals(ResourceKind.GEOMETRY_PROGRAM, geometryPrograms.single().resourceKey.kind)
        assertTrue(externals.all { it.rawKey.stableId == it.resourceKey.stableId })
    }

    @Test
    fun distinctLocatorsMayCollapseToOneEqualPrivateKeyWithoutRentile() {
        val collapsedToken = "one-private-key"
        val resolver = RecordingPrivateKeyResolver(
            mapOf(
                ("first-sticker" to ResourceClass.STICKER_IMAGE) to collapsedToken,
                ("second-sticker" to ResourceClass.STICKER_IMAGE) to collapsedToken,
            ),
        )
        val planned = planSuccess(
            planningCore(resolver),
            request(
                plan = framePlan(stickers = listOf(sticker("first-sticker"), sticker("second-sticker"))),
            ),
        )

        val externals = planned.staticResourceTraversal.filterIsInstance<StaticResourceReference.External>()
        assertEquals(2, externals.size)
        assertEquals(2, resolver.calls.size)
        assertEquals(RentilePrivateKey(collapsedToken), externals[0].privateRentileKey)
        assertEquals(externals[0].privateRentileKey, externals[1].privateRentileKey)
        assertNotEquals(externals[0].locator, externals[1].locator)
        assertNotEquals(externals[0].rawKey, externals[1].rawKey)
        assertNotEquals(externals[0].resourceKey, externals[1].resourceKey)
    }

    @Test
    fun noFailingPlanResolvesAnyPrivateKey() {
        val failingRequests = listOf(
            // The globe's own tile-budget failure. This entry used to be a bare GLOBE plan, which
            // failed for being a globe at all; since task 10 it has to fail for a reason a globe
            // frame can actually have, or it stops testing the ordering it is here for.
            request(
                plan = framePlan(
                    projectionMode = ProjectionMode.GLOBE,
                    camera = Camera(0.0, 0.0, 4.0, 0.0, 0.0),
                    frameIndex = 11L,
                ),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
                maximumBasemapTileInstances = 1,
            ),
            request(plan = framePlan(camera = Camera(90.0, 0.0, 0.0, 0.0, 0.0), frameIndex = 12L)),
            request(
                plan = framePlan(frameIndex = 13L),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
                maximumBasemapTileInstances = 1,
            ),
            request(
                plan = framePlan(
                    frameIndex = 14L,
                    geometries = listOf(
                        geometry(
                            topLeft = Vector3(20.0, 0.0, 0.0),
                            bottomRight = Vector3(10.0, 1.0, 0.0),
                            shaderPair = ShaderPair("missing directive", "also missing directive"),
                        ),
                    ),
                ),
            ),
        )

        for (failingRequest in failingRequests) {
            val resolver = RecordingPrivateKeyResolver()
            val planningCore = planningCore(resolver)

            assertIs<FramePlanningOutcome.Failure>(planningCore.plan(failingRequest))
            assertEquals(emptyList(), resolver.calls)

            val afterFailure = planSuccess(
                planningCore,
                request(
                    plan = framePlan(frameIndex = 21L, stickers = listOf(sticker("later-sticker"))),
                ),
            )
            assertEquals(
                listOf(expectedExternal("later-sticker", ResourceClass.STICKER_IMAGE)),
                afterFailure.staticResourceTraversal,
            )
        }
    }

    /**
     * A uniform or texture name that is not Unicode scalar values -- an isolated surrogate -- is refused
     * as the Frame Identity encoding refused it before ADR 0090 removed that encoding: the same
     * `IllegalArgumentException` with the same message, after spatial planning and before any resource
     * is traversed, on every drawn thing that carries such a map.
     */
    @Test
    fun aShaderNameThatIsNotUnicodeScalarsIsRefusedAfterSpatialPlanningAndBeforeTheTraversal() {
        val loneHigh = "uName\uD800"
        val loneLow = "\uDC00uName"
        val value = mapOf(loneHigh to ShaderValue.Scalar(1f))
        val texture = mapOf(loneLow to ResourceLocator("named-texture"))
        fun badGeometry(
            uniforms: Map<String, ShaderValue> = emptyMap(),
            textures: Map<String, ResourceLocator> = emptyMap(),
        ): Geometry = Geometry(
            topLeft = Vector3(20.0, 0.0, 0.0),
            bottomRight = Vector3(10.0, 1.0, 0.0),
            shaderPair = shaderPair("names"),
            uniforms = uniforms,
            textures = textures,
        )
        fun badSticker(
            uniforms: Map<String, ShaderValue> = emptyMap(),
            textures: Map<String, ResourceLocator> = emptyMap(),
        ): Sticker = Sticker(
            screenPlacement(),
            ResourceLocator("named-sticker"),
            shader = StickerShader(validShader("sticker"), uniforms = uniforms, textures = textures),
        )
        fun backdropPlan(backdrop: Backdrop): FramePlan = FramePlan(
            frameIndex = 1L,
            camera = Camera(0.0, 0.0, 0.0, 0.0, 0.0),
            stickers = listOf(sticker("named-sticker")),
            backdrop = backdrop,
        )
        val refused = listOf(
            framePlan(stickers = listOf(sticker("named-sticker")), geometries = listOf(badGeometry(uniforms = value))),
            framePlan(stickers = listOf(sticker("named-sticker")), geometries = listOf(badGeometry(textures = texture))),
            framePlan(stickers = listOf(badSticker(uniforms = value))),
            framePlan(stickers = listOf(badSticker(textures = texture))),
            backdropPlan(Backdrop.Shader(shaderPair("backdrop"), uniforms = value)),
            backdropPlan(Backdrop.Shader(shaderPair("backdrop"), textures = texture)),
        )

        for (plan in refused) {
            val resolver = RecordingPrivateKeyResolver()
            val failure = assertFailsWith<IllegalArgumentException> {
                planningCore(resolver).plan(request(plan = plan))
            }
            assertEquals("canonical UTF-8 value must contain Unicode scalar values", failure.message)
            assertEquals(emptyList(), resolver.calls)
        }

        // Spatial planning runs first, so a plan that fails there reports that failure, not the name.
        val spatialFailureResolver = RecordingPrivateKeyResolver()
        assertFailure(
            planningCore(spatialFailureResolver).plan(
                request(
                    plan = framePlan(
                        frameIndex = 13L,
                        geometries = listOf(badGeometry(uniforms = value)),
                    ),
                    outputPixelSize = OutputPixelSize(1024, 1024),
                    basemapStyle = ResourceLocator("style-document"),
                    maximumBasemapTileInstances = 1,
                ),
            ),
            RenGErrorCode.RESOURCE_LIMIT_EXCEEDED,
            "basemapTileInstances",
        )
        assertEquals(emptyList(), spatialFailureResolver.calls)

        // A surrogate pair is one scalar value and plans like any other name.
        val pair = "uName\uD83D\uDE00"
        planSuccess(
            planningCore(RecordingPrivateKeyResolver()),
            request(
                plan = framePlan(
                    stickers = listOf(badSticker(uniforms = mapOf(pair to ShaderValue.Scalar(1f)))),
                    geometries = listOf(badGeometry(textures = mapOf(pair to ResourceLocator("paired-texture")))),
                ),
            ),
        )
    }

    /**
     * The view is the construction snapshot itself -- the same instance however often it is read, and
     * still independent of the caller's list -- while the copying getter keeps returning a fresh list.
     */
    @Test
    fun theTraversalViewIsTheSnapshotAndTheGetterStillCopies() {
        val planned = planSuccess(
            planningCore(RecordingPrivateKeyResolver()),
            request(plan = framePlan(stickers = listOf(sticker("view-sticker")))),
        )
        val first = expectedExternal("view-sticker", ResourceClass.STICKER_IMAGE)
        val traversalInput = mutableListOf<StaticResourceReference>(first)
        val core = PlannedFrameCore(
            spatialPlan = planned.spatialPlan,
            staticResourceTraversal = traversalInput,
        )
        traversalInput.clear()

        assertSame(core.staticResourceTraversalView, core.staticResourceTraversalView)
        assertEquals(listOf(first), core.staticResourceTraversalView)
        assertNotSame(core.staticResourceTraversalView, core.staticResourceTraversal)
        assertNotSame(core.staticResourceTraversal, core.staticResourceTraversal)
        assertEquals(core.staticResourceTraversal, core.staticResourceTraversalView)
    }

    @Test
    fun plannedFrameCoreSnapshotsItsTraversalAndUsesStructuralEquality() {
        val resolver = RecordingPrivateKeyResolver()
        val planned = planSuccess(
            planningCore(resolver),
            request(plan = framePlan(stickers = listOf(sticker("snapshot-sticker")))),
        )
        val first = expectedExternal("snapshot-sticker", ResourceClass.STICKER_IMAGE)
        val second = expectedExternal("other-sticker", ResourceClass.STICKER_IMAGE)
        val traversalInput = mutableListOf<StaticResourceReference>(first)
        val core = PlannedFrameCore(
            spatialPlan = planned.spatialPlan,
            staticResourceTraversal = traversalInput,
        )

        traversalInput[0] = second
        val firstRead = core.staticResourceTraversal
        assertEquals(listOf(first), firstRead)
        assertEquals(listOf(first), core.staticResourceTraversal)
        assertNotSame(firstRead, core.staticResourceTraversal)

        val structurallyEqual = PlannedFrameCore(
            spatialPlan = planned.spatialPlan,
            staticResourceTraversal = listOf(expectedExternal("snapshot-sticker", ResourceClass.STICKER_IMAGE)),
        )
        val different = PlannedFrameCore(
            spatialPlan = planned.spatialPlan,
            staticResourceTraversal = listOf(second),
        )

        assertEquals(structurallyEqual, core)
        assertEquals(structurallyEqual.hashCode(), core.hashCode())
        assertNotEquals(different, core)
        assertEquals(listOf(first), planned.staticResourceTraversal)

        val otherCamera = planSuccess(
            planningCore(resolver),
            request(
                plan = framePlan(
                    frameIndex = 42L,
                    camera = Camera(0.0, 0.0, 5.0, 0.0, 0.0),
                    stickers = listOf(sticker("snapshot-sticker")),
                ),
            ),
        )
        val differentSpatialPlan = PlannedFrameCore(
            spatialPlan = otherCamera.spatialPlan,
            staticResourceTraversal = listOf(first),
        )

        assertNotEquals(planned.spatialPlan, otherCamera.spatialPlan)
        assertNotEquals(differentSpatialPlan, core)
        assertNotEquals(differentSpatialPlan.hashCode(), core.hashCode())
        assertNotEquals(different.hashCode(), core.hashCode())
    }

    @Test
    fun plannedFrameCoreRejectsATraversalContradictingItsSpatialPlan() {
        val resolver = RecordingPrivateKeyResolver()
        val planningCore = planningCore(resolver)
        val stickerOnly = planSuccess(
            planningCore,
            request(plan = framePlan(frameIndex = 31L, stickers = listOf(sticker("guard-sticker")))),
        )
        val withGeometry = planSuccess(
            planningCore,
            request(
                plan = framePlan(
                    frameIndex = 32L,
                    stickers = listOf(sticker("guard-sticker")),
                    geometries = listOf(
                        geometry(Vector3(20.0, 0.0, 0.0), Vector3(10.0, 1.0, 0.0), shaderPair("guard")),
                    ),
                ),
            ),
        )
        val activeBasemap = planSuccess(
            planningCore,
            request(
                plan = framePlan(frameIndex = 33L, stickers = listOf(sticker("guard-sticker"))),
                outputPixelSize = OutputPixelSize(1024, 1024),
                basemapStyle = ResourceLocator("style-document"),
            ),
        )
        val stickerReference = expectedExternal("guard-sticker", ResourceClass.STICKER_IMAGE)
        val styleReference = expectedExternal("style-document", ResourceClass.BASEMAP_STYLE)
        val guardProgram = expectedGeometryProgram(shaderPair("guard"))
        val otherProgram = expectedGeometryProgram(shaderPair("other"))

        assertFailsWith<IllegalArgumentException> {
            PlannedFrameCore(
                spatialPlan = withGeometry.spatialPlan,
                staticResourceTraversal = listOf(stickerReference),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedFrameCore(
                spatialPlan = stickerOnly.spatialPlan,
                staticResourceTraversal = listOf(stickerReference, guardProgram),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedFrameCore(
                spatialPlan = withGeometry.spatialPlan,
                staticResourceTraversal = listOf(stickerReference, otherProgram),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedFrameCore(
                spatialPlan = stickerOnly.spatialPlan,
                staticResourceTraversal = listOf(styleReference, stickerReference),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            PlannedFrameCore(
                spatialPlan = activeBasemap.spatialPlan,
                staticResourceTraversal = listOf(styleReference, styleReference, stickerReference),
            )
        }

        assertEquals(listOf(stickerReference, guardProgram), withGeometry.staticResourceTraversal)
        assertEquals(listOf(styleReference, stickerReference), activeBasemap.staticResourceTraversal)
    }

    @Test
    fun staticExternalReferencesAcceptOnlyTheStaticDirectResourceClasses() {
        val deriver = ResourceKeyDeriver(PureKotlinSha256)
        val staticDirect = setOf(
            ResourceClass.BASEMAP_STYLE,
            ResourceClass.STICKER_IMAGE,
            ResourceClass.BACKDROP_IMAGE,
            ResourceClass.MODEL_GLB,
            ResourceClass.MODEL_TEXTURE,
        )

        for (resourceClass in ResourceClass.entries) {
            val locator = ResourceLocator("static-direct-probe")
            val derived = deriver.external(resourceClass, locator)
            val construct = {
                StaticResourceReference.External(
                    resourceClass = resourceClass,
                    locator = locator,
                    maximumResponseBytes = 1L,
                    resourceKey = derived.key,
                    rawKey = requireNotNull(derived.rawKey),
                    privateRentileKey = RentilePrivateKey("private"),
                    canonicalIdentity = derived.identity,
                )
            }

            if (resourceClass in staticDirect) {
                assertEquals(resourceClass, construct().resourceClass)
            } else {
                assertFailsWith<IllegalArgumentException> { construct() }
            }
        }
    }

    @Test
    fun staticResourceReferenceRequiresConsistentDerivedKeys() {
        val deriver = ResourceKeyDeriver(PureKotlinSha256)
        val sticker = deriver.external(ResourceClass.STICKER_IMAGE, ResourceLocator("consistent-sticker"))
        val texture = deriver.external(ResourceClass.MODEL_TEXTURE, ResourceLocator("consistent-texture"))
        val program = deriver.geometryProgram(shaderPair("consistent"))

        assertFailsWith<IllegalArgumentException> {
            StaticResourceReference.External(
                resourceClass = ResourceClass.MODEL_TEXTURE,
                locator = ResourceLocator("consistent-sticker"),
                maximumResponseBytes = 1L,
                resourceKey = sticker.key,
                rawKey = requireNotNull(sticker.rawKey),
                privateRentileKey = RentilePrivateKey("private"),
                canonicalIdentity = sticker.identity,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StaticResourceReference.External(
                resourceClass = ResourceClass.MODEL_TEXTURE,
                locator = ResourceLocator("consistent-texture"),
                maximumResponseBytes = 1L,
                resourceKey = texture.key,
                rawKey = requireNotNull(sticker.rawKey),
                privateRentileKey = RentilePrivateKey("private"),
                canonicalIdentity = texture.identity,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StaticResourceReference.External(
                resourceClass = ResourceClass.MODEL_TEXTURE,
                locator = ResourceLocator("consistent-texture"),
                maximumResponseBytes = 0L,
                resourceKey = texture.key,
                rawKey = requireNotNull(texture.rawKey),
                privateRentileKey = RentilePrivateKey("private"),
                canonicalIdentity = texture.identity,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StaticResourceReference.External(
                resourceClass = ResourceClass.MODEL_TEXTURE,
                locator = ResourceLocator("consistent-texture"),
                maximumResponseBytes = 1L,
                resourceKey = texture.key,
                rawKey = requireNotNull(texture.rawKey),
                privateRentileKey = RentilePrivateKey("private"),
                canonicalIdentity = program.identity,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StaticResourceReference.GeometryProgram(
                shaderPair = shaderPair("consistent"),
                resourceKey = sticker.key,
                canonicalIdentity = sticker.identity,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StaticResourceReference.GeometryProgram(
                shaderPair = shaderPair("consistent"),
                resourceKey = program.key,
                canonicalIdentity = texture.identity,
            )
        }
    }

    private fun planningCore(
        resolver: RentilePrivateKeyResolver,
    ): FramePlanningCore = FramePlanningCore(
        resourceKeyDeriver = ResourceKeyDeriver(PureKotlinSha256),
        rentilePrivateKeyResolver = resolver,
    )

    private fun request(
        plan: FramePlan,
        outputPixelSize: OutputPixelSize = OutputPixelSize(100, 100),
        basemapStyle: ResourceLocator? = null,
        resourceLimits: ResourceLimits = ResourceLimits(),
        maximumBasemapTileInstances: Int = 512,
        previousSelectedLod: Int? = null,
    ): FramePlanningRequest = FramePlanningRequest(
        plan = plan,
        outputPixelSize = outputPixelSize,
        basemapStyle = basemapStyle,
        resourceLimits = resourceLimits,
        maximumBasemapTileInstances = maximumBasemapTileInstances,
        previousSelectedLod = previousSelectedLod,
    )

    private fun framePlan(
        frameIndex: Long = 1L,
        camera: Camera = Camera(0.0, 0.0, 0.0, 0.0, 0.0),
        projectionMode: ProjectionMode = ProjectionMode.MERCATOR,
        drawBasemap: Boolean = true,
        drawLabels: Boolean = true,
        stickers: List<Sticker> = emptyList(),
        models: List<Model> = emptyList(),
        geometries: List<Geometry> = emptyList(),
    ): FramePlan = FramePlan(
        frameIndex = frameIndex,
        camera = camera,
        projectionMode = projectionMode,
        drawBasemap = drawBasemap,
        drawLabels = drawLabels,
        stickers = stickers,
        models = models,
        geometries = geometries,
    )

    private fun planSuccess(
        planningCore: FramePlanningCore,
        request: FramePlanningRequest,
    ): PlannedFrameCore = assertIs<FramePlanningOutcome.Success>(planningCore.plan(request)).planned

    private fun assertFailure(
        outcome: FramePlanningOutcome,
        code: RenGErrorCode,
        fieldName: String,
    ): FramePlanningOutcome.Failure {
        val failure = assertIs<FramePlanningOutcome.Failure>(outcome)
        assertEquals(code, failure.failure.code)
        assertEquals(PipelineStage.FRAME_PLANNING, failure.failure.stage)
        val diagnostic = assertNotNull(failure.failure.diagnostic)
        assertEquals(DiagnosticCode.FAILURE_CONTEXT, diagnostic.code)
        assertEquals(DiagnosticSeverity.ERROR, diagnostic.severity)
        assertEquals(PipelineStage.FRAME_PLANNING, diagnostic.stage)
        assertEquals(fieldName, diagnostic.fieldName)
        return failure
    }

    private fun expectedExternal(
        locator: String,
        resourceClass: ResourceClass,
        resourceLimits: ResourceLimits = ResourceLimits(),
    ): StaticResourceReference.External {
        val derived = ResourceKeyDeriver(PureKotlinSha256).external(resourceClass, ResourceLocator(locator))
        return StaticResourceReference.External(
            resourceClass = resourceClass,
            locator = ResourceLocator(locator),
            maximumResponseBytes = resourceLimits.maximumBytesFor(resourceClass),
            resourceKey = derived.key,
            rawKey = requireNotNull(derived.rawKey),
            privateRentileKey = RentilePrivateKey(privateKeyToken(locator, resourceClass)),
            canonicalIdentity = derived.identity,
        )
    }

    private fun expectedGeometryProgram(shaderPair: ShaderPair): StaticResourceReference.GeometryProgram {
        val derived = ResourceKeyDeriver(PureKotlinSha256).geometryProgram(shaderPair)
        return StaticResourceReference.GeometryProgram(
            shaderPair = shaderPair,
            resourceKey = derived.key,
            canonicalIdentity = derived.identity,
        )
    }

    private fun sticker(locator: String): Sticker = Sticker(screenPlacement(), ResourceLocator(locator))

    // MAP, not SCREEN: ADR 0029 refuses a SCREEN-positioned Model at frame planning, and this
    // helper's models are used throughout this file to exercise static resource traversal and
    // identity/dedup behaviour, none of which is about draw regime.
    private fun model(glb: String, texture: String? = null): Model = Model(
        placement = mapPlacement(),
        glb = ResourceLocator(glb),
        texture = texture?.let(::ResourceLocator),
    )

    private fun geometry(
        topLeft: Vector3,
        bottomRight: Vector3,
        shaderPair: ShaderPair,
        textures: Map<String, ResourceLocator> = emptyMap(),
    ): Geometry = Geometry(topLeft = topLeft, bottomRight = bottomRight, shaderPair = shaderPair, textures = textures)

    private fun shaderPair(suffix: String): ShaderPair = ShaderPair(
        vertexSource = validShader("$suffix-vertex"),
        fragmentSource = validShader("$suffix-fragment"),
    )

    private fun validShader(suffix: String): String = "#version 300 es\n// $suffix"

    private fun screenPlacement(): Placement = Placement(
        positionMode = AnchoringMode.SCREEN,
        position = Vector3(10.0, 20.0, 0.0),
        rotationMode = AnchoringMode.SCREEN,
        rotation = Vector3(0.0, 0.0, 0.0),
        scaleMode = AnchoringMode.SCREEN,
        scale = 1.0,
    )

    private fun mapPlacement(): Placement = Placement(
        positionMode = AnchoringMode.MAP,
        position = Vector3(10.0, 20.0, 0.0),
        rotationMode = AnchoringMode.MAP,
        rotation = Vector3(0.0, 0.0, 0.0),
        scaleMode = AnchoringMode.MAP,
        scale = 1.0,
    )

    private class RecordingPrivateKeyResolver(
        private val tokensByRoute: Map<Pair<String, ResourceClass>, String> = emptyMap(),
    ) : RentilePrivateKeyResolver {
        private val callSnapshot = mutableListOf<Pair<ResourceLocator, ResourceClass>>()

        val calls: List<Pair<ResourceLocator, ResourceClass>> get() = ArrayList(callSnapshot)

        override fun resolve(
            locator: ResourceLocator,
            resourceClass: ResourceClass,
        ): RentilePrivateKey {
            callSnapshot += locator to resourceClass
            val token = tokensByRoute[locator.value to resourceClass]
                ?: privateKeyToken(locator.value, resourceClass)
            return RentilePrivateKey(token)
        }
    }

    private companion object {
        fun privateKeyToken(locator: String, resourceClass: ResourceClass): String =
            "private-key:$locator:${resourceClass.name}"
    }
}
