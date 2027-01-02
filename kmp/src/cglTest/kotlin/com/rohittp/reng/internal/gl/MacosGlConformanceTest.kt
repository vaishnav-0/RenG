package com.rohittp.reng.internal.gl

import com.rohittp.reng.BASEMAP_READBACK_PIXELS
import com.rohittp.reng.GLOBE_GROUND_READBACK_PIXELS
import com.rohittp.reng.GROUND_CULL_READBACK_PIXELS
import com.rohittp.reng.LATITUDE_PROBE_PIXELS
import com.rohittp.reng.MODEL_READBACK_PIXELS
import com.rohittp.reng.runBasemapReadbackSuite
import com.rohittp.reng.GEOMETRY_SUBDIVISION_READBACK_PIXELS
import com.rohittp.reng.ProjectionMode
import com.rohittp.reng.runGeometryDrapeReadbackSuite
import com.rohittp.reng.runGeometrySubdivisionReadbackSuite
import com.rohittp.reng.GEOMETRY_BLEND_READBACK_PIXELS
import com.rohittp.reng.runGeometryBlendReadbackSuite
import com.rohittp.reng.LAYER_ORDER_READBACK_PIXELS
import com.rohittp.reng.runLayerOrderReadbackSuite
import com.rohittp.reng.LIGHTING_READBACK_PIXELS
import com.rohittp.reng.WATER_READBACK_PIXELS
import com.rohittp.reng.IMAGE_TEXTURE_READBACK_PIXELS
import com.rohittp.reng.runLightingReadbackSuite
import com.rohittp.reng.LINE_READBACK_PIXELS
import com.rohittp.reng.runLine3DReadbackSuite
import com.rohittp.reng.runWaterReadbackSuite
import com.rohittp.reng.runImageTextureReadbackSuite
import com.rohittp.reng.BLOOM_READBACK_PIXELS
import com.rohittp.reng.runBloomReadbackSuite
import com.rohittp.reng.runBloomPerElementReadbackSuite
import com.rohittp.reng.BLOOM_PER_ELEMENT_PIXELS
import com.rohittp.reng.STICKER_OPACITY_READBACK_PIXELS
import com.rohittp.reng.runStickerOpacityReadbackSuite
import com.rohittp.reng.EXTERNAL_FRAME_READBACK_PIXELS
import com.rohittp.reng.runExternalFrameReadbackSuite
import com.rohittp.reng.STICKER_SHADER_READBACK_PIXELS
import com.rohittp.reng.runStickerShaderReadbackSuite
import com.rohittp.reng.GLOBE_FRAME_READBACK_PIXELS
import com.rohittp.reng.runGlobeFrameReadbackSuite
import com.rohittp.reng.GROUND_ANCHOR_READBACK_PIXELS
import com.rohittp.reng.TERRAIN_FRAME_READBACK_PIXELS
import com.rohittp.reng.runGlobeGroundReadbackSuite
import com.rohittp.reng.runTerrainFrameReadbackSuite
import com.rohittp.reng.DEPTH_READBACK_PIXELS
import com.rohittp.reng.DISPLACEMENT_READBACK_PIXELS
import com.rohittp.reng.SHADING_READBACK_PIXELS
import com.rohittp.reng.runGroundAnchorReadbackSuite
import com.rohittp.reng.runGroundCullReadbackSuite
import com.rohittp.reng.runGroundDepthReadback
import com.rohittp.reng.runGroundDisplacementReadback
import com.rohittp.reng.runGroundShadingReadback
import com.rohittp.reng.runLatitudePrecisionProbeSuite
import com.rohittp.reng.runVertexTextureFetchProbeSuite
import com.rohittp.reng.runModelReadbackSuite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The Apple core-profile readback gates, shared by `macosArm64Test` (Kotlin/Native over
 * `platform.OpenGL3`) and `jvmTest` (the JVM over LWJGL's CGL, ADR 0091). Both runs ask CGL for the
 * same pixel format, so they reach the same driver and must read back the same pixels; only the
 * marshalling of each GL call differs. The context is the one platform piece: see
 * [CglCoreProfileContext].
 */
class MacosGlConformanceTest {
    @Test fun theSuitePassesOnARealAppleCoreProfileContext() {
        val fixture = CglCoreProfileContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, CONFORMANCE_SURFACE_PIXELS, CONFORMANCE_SURFACE_PIXELS)
            binding.scissor(0, 0, CONFORMANCE_SURFACE_PIXELS, CONFORMANCE_SURFACE_PIXELS)

            val report = runGlConformanceSuite(binding, fixture.probe, ShaderDialect.DESKTOP)
            assertEquals(ShaderDialect.DESKTOP, report.dialect)
            assertEquals(10, report.checks.size)
            assertTrue(report.rendererName.isNotBlank())
            // A hosted runner reports "Apple Software Renderer"; a developer's machine reports
            // "4.1 Metal - 90.5". Cycle E must key golden baselines by this string and the dialect.
            println("RenG conformance renderer: ${report.rendererName} / ${report.versionText}")
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle E's gate, on a real Apple core-profile context — the desktop-dialect half of the pair
     * whose GLES half runs in `LinuxGlConformanceTest`. See `runBasemapReadbackSuite` for exactly
     * what this catches and what it does not.
     */
    @Test fun theBasemapReadbackSuitePassesOnARealAppleCoreProfileContext() {
        runReadbackOn(MacosGlRenderer.DEFAULT)
    }

    /**
     * Cycle F-2's gate, on the same real Apple core-profile context: a GLB drawn through the public
     * API, read back, and asserted in pixels. Every other model assertion in the tree is a call log
     * against a fake, and the basemap cycle is why that is not enough — see `runModelReadbackSuite`
     * for exactly what this catches and, more importantly, what it does not.
     */
    @Test fun theModelReadbackSuitePassesOnARealAppleCoreProfileContext() {
        val fixture = CglCoreProfileContext.createOrNull(MacosGlRenderer.DEFAULT)
            ?: throw AssertionError("the default Apple renderer must be available on a developer machine")
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, MODEL_READBACK_PIXELS, MODEL_READBACK_PIXELS)
            binding.scissor(0, 0, MODEL_READBACK_PIXELS, MODEL_READBACK_PIXELS)
            runBlocking { runModelReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
        } finally {
            fixture.destroy()
        }
    }

    /**
     * The same gate on Apple's CPU rasteriser, which is the *only* driver a hosted GitHub macOS
     * runner has.
     *
     * Without this a developer's whole macOS signal comes from one GPU. That is how `0.3.0` failed
     * closed: the readback suite passed on an M3 Max and failed on the runner, and nothing on a
     * developer's machine could reproduce it. The software renderer is a genuinely different
     * rasteriser — it reports `GL_SUBPIXEL_BITS = 10` where the Metal path reports 4 — so it is the
     * cheapest honest answer to "does this assertion survive a driver we do not own".
     *
     * It skips rather than fails when the renderer is unavailable: this is a portability probe, not
     * a contract about which renderers a Mac must expose.
     */
    @Test fun theBasemapReadbackSuitePassesOnAppleSoftwareRenderer() {
        runReadbackOn(MacosGlRenderer.SOFTWARE)
    }

    /**
     * Cycle E-labels task 7's gate, on both Apple rasterisers this machine can offer.
     *
     * The glyph atlas is the one texture RenG uploads that neither `defaultSamplerStateFor` answer
     * fits, and the half of that choice with a visible consequence — linear filtering over the
     * `TextureContent.DATA` default's `GL_NEAREST` — is invisible to every assertion made against a
     * fake. See `runGlyphAtlasSamplerReadback` for what each of its three draws discriminates.
     *
     * Run twice deliberately: filtering is not rasterisation, so the software renderer is expected
     * to agree with the GPU here, and a disagreement is exactly the thing worth finding early. It
     * skips when a renderer is unavailable, like the basemap readback above.
     */
    @Test fun theGlyphAtlasSamplerReadbackPassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG glyph atlas readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                println("RenG glyph atlas readback driver: ${binding.getString(GL_RENDERER)}")
                binding.viewport(0, 0, GLYPH_ATLAS_READBACK_PIXELS, GLYPH_ATLAS_READBACK_PIXELS)
                binding.scissor(0, 0, GLYPH_ATLAS_READBACK_PIXELS, GLYPH_ATLAS_READBACK_PIXELS)
                runGlyphAtlasSamplerReadback(binding)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle E-labels task 8's gate, on both Apple rasterisers this machine can offer.
     *
     * Three glyph quads, six colours and one `glDrawElements`. The call-log suite pins that it *is*
     * one draw; nothing in a fake can pin that the shader links, that the five interleaved attribute
     * offsets line up with what the linked program reads, that a y-down screen pixel reaches clip
     * space the right way up, or that the halo band admits a field value the fill band does not.
     * See `runLabelReadbackSuite` for exactly what each pixel discriminates.
     *
     * Run on both rasterisers because the quads here are small -- eight pixels across -- and the
     * large-quad defect that cost `0.3.0` a publication was a rasteriser property rather than a RenG
     * one. Task 18's `measureGlyphQuadRasterisation` now opens the suite and measures exactly that:
     * **0** disagreeing pixels on each of these two drivers, and 0 again on the iOS simulator's copy
     * of the software rasteriser, where the ground's own footprints disagree over 3,040. It skips
     * rather than fails when a renderer is unavailable.
     */
    @Test fun theLabelReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG label readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                println("RenG label readback driver: ${binding.getString(GL_RENDERER)}")
                binding.viewport(0, 0, LABEL_READBACK_PIXELS, LABEL_READBACK_PIXELS)
                binding.scissor(0, 0, LABEL_READBACK_PIXELS, LABEL_READBACK_PIXELS)
                runLabelReadbackSuite(binding)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * E-labels task 22's gate, on both Apple rasterisers this machine can offer.
     *
     * Three icon quads over one sprite atlas, and every assertion turns on the distinction the whole
     * pipeline exists for: an atlas texel at half coverage draws at half coverage rather than being
     * thresholded away at the glyph outline's iso-value, `icon-color` reaches an `sdf` sprite and
     * only an `sdf` sprite, and `icon-opacity` attenuates artwork the tint never touches. See
     * `runIconReadbackSuite` for what each texel discriminates and why a saturated fixture proves
     * none of it.
     *
     * Both rasterisers, as the label readback runs on both, and for the same reason: these quads are
     * eight pixels across and the defect that cost `0.3.0` a publication was a large-quad property
     * of the software rasteriser rather than a RenG one.
     */
    @Test fun theIconReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG icon readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                println("RenG icon readback driver: ${binding.getString(GL_RENDERER)}")
                binding.viewport(0, 0, ICON_READBACK_PIXELS, ICON_READBACK_PIXELS)
                binding.scissor(0, 0, ICON_READBACK_PIXELS, ICON_READBACK_PIXELS)
                runIconReadbackSuite(binding)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle G task 6's gate (ADR 0038), on both Apple rasterisers this machine can offer: a globe
     * ground pass removes a back-facing patch, a mercator one keeps it whatever the caller left
     * enabled, and no mercator pixel moves in either winding.
     *
     * Both rasterisers in one case rather than two, because the assertion is about RenG's own state
     * changes rather than about a fill rule — the patch is entirely on-screen, so the large-quad
     * defect that splits these two drivers apart in `runBasemapReadbackSuite` cannot reach it.
     */
    @Test fun theGroundCullReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG ground-cull readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, GROUND_CULL_READBACK_PIXELS, GROUND_CULL_READBACK_PIXELS)
                binding.scissor(0, 0, GROUND_CULL_READBACK_PIXELS, GROUND_CULL_READBACK_PIXELS)
                runGroundCullReadbackSuite(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle E-terrain task 8's gate, on both Apple rasterisers: does a DEM move the ground by the
     * right number of pixels, and does a DEM with no relief leave it exactly alone.
     *
     * Run on the software rasteriser as well as the GPU because the assertions are integer pixel
     * *differences* between two frames of the same fixture, which is the shape that survives a
     * different fill rule — and because `0.3.0`'s failed publication is the standing reminder that a
     * developer's whole macOS signal otherwise comes from one driver. See
     * `runGroundDisplacementReadback` for what each of its five cases discriminates.
     */

    /**
     * Cycle E-terrain task 11's gate: does `RendererConfiguration.terrainShading` change a slope's
     * ink, leave ground with no relief byte-identically alone, and change nothing at all when it is
     * off. `runGroundShadingReadback` says what each of its seven cases discriminates.
     */
    @Test fun theGroundShadingReadbackPassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG ground shading readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, SHADING_READBACK_PIXELS, SHADING_READBACK_PIXELS)
                binding.scissor(0, 0, SHADING_READBACK_PIXELS, SHADING_READBACK_PIXELS)
                runGroundShadingReadback(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    @Test fun theGroundDisplacementReadbackPassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG ground displacement readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, DISPLACEMENT_READBACK_PIXELS, DISPLACEMENT_READBACK_PIXELS)
                binding.scissor(0, 0, DISPLACEMENT_READBACK_PIXELS, DISPLACEMENT_READBACK_PIXELS)
                runGroundDisplacementReadback(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * **Cycle E-terrain task 9's gate, on both Apple rasterisers: ADR 0039's conditional depth write, in pixels.** A
     * model behind a displaced ground is hidden by it, a model in front of it is not, the ground
     * resolves against itself by depth in both projections, and a frame with **no** terrain still
     * lets a model below its flat ground paint over it -- which is the condition rather than the
     * write, and the half that keeps ADR 0027 intact in the 28 of 34 corpus styles that declare no
     * terrain. `runGroundDepthReadback` says what each of its five cases discriminates.
     */
    @Test fun theGroundDepthReadbackPassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG ground depth readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, DEPTH_READBACK_PIXELS, DEPTH_READBACK_PIXELS)
                binding.scissor(0, 0, DEPTH_READBACK_PIXELS, DEPTH_READBACK_PIXELS)
                runGroundDepthReadback(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle G task 7's gate: the globe ground's own geometry, on both Apple rasterisers this machine
     * can offer.
     *
     * Both rather than one, and deliberately so. `measureLargeQuadRasterisation` records that
     * `Apple Software Renderer` drops quads reaching far outside the viewport — the shape every
     * Mercator ground tile has — and a globe ground patch is the opposite shape: one cell of a
     * subdivided grid, a few pixels across and entirely on-screen. Whether that driver's verdict
     * differs between the two modes is a measurement rather than a deduction, so this runs the suite
     * on both and the suite prints its silhouette and convergence numbers for each.
     */
    @Test fun theGlobeGroundReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG globe ground readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, GLOBE_GROUND_READBACK_PIXELS, GLOBE_GROUND_READBACK_PIXELS)
                binding.scissor(0, 0, GLOBE_GROUND_READBACK_PIXELS, GLOBE_GROUND_READBACK_PIXELS)
                runGlobeGroundReadbackSuite(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle G task 12's gate: a `ProjectionMode.GLOBE` frame through the **public** API, on both
     * Apple rasterisers this machine can offer.
     *
     * Both rather than one, because this suite is the only globe case that draws a **Mercator**
     * frame too — the cross-mode comparison needs one — and a Mercator ground tile is exactly the
     * far-off-screen quad `Apple Software Renderer` drops. The suite measures that driver with
     * `measureLargeQuadRasterisation` and stands its Mercator ground-coverage assertion down out
     * loud when the probe distrusts it, so running here on both rasterisers is what exercises the
     * stand-down rather than only the trusted path.
     */
    @Test fun theGlobeFrameReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG globe frame readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, GLOBE_FRAME_READBACK_PIXELS, GLOBE_FRAME_READBACK_PIXELS)
                binding.scissor(0, 0, GLOBE_FRAME_READBACK_PIXELS, GLOBE_FRAME_READBACK_PIXELS)
                runBlocking { runGlobeFrameReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle G task 11's probe, on both Apple rasterisers this machine can offer.
     *
     * Both rather than one, because the whole subject is what a *driver* does to a transcendental
     * function and these are two different implementations of them — the Metal path and Apple's CPU
     * rasteriser, which is also the only driver a hosted GitHub macOS runner has. Neither is a Mali,
     * which is the family MapLibre measured 200–300 metres of latitude error on and the family RenG
     * has never run on; ADR 0033 is why no real mobile GPU appears here at all. The probe prints its
     * measured numbers per driver rather than concluding anything about the ones it cannot reach.
     */
    @Test fun theLatitudePrecisionProbePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG latitude precision probe: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, LATITUDE_PROBE_PIXELS, LATITUDE_PROBE_PIXELS)
                binding.scissor(0, 0, LATITUDE_PROBE_PIXELS, LATITUDE_PROBE_PIXELS)
                runLatitudePrecisionProbeSuite(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * E-terrain preflight: can a vertex shader read a DEM, on both Apple rasterisers?
     *
     * Same two drivers and the same reason as the latitude probe above — the Metal path and the CPU
     * rasteriser a hosted runner is limited to. A vertex texture fetch is the difference between
     * uploading a DEM once per tile and re-baking a vertex buffer whenever the granularity moves,
     * so which of the two E-terrain can rely on is a property of the drivers rather than a
     * preference.
     */
    @Test fun theVertexTextureFetchProbePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println(
                    "RenG vertex texture fetch probe: skipped, $renderer is unavailable on this machine",
                )
                return@forEach
            }
            try {
                val binding = bindOrFail()
                runVertexTextureFetchProbeSuite(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * Cycle G task 9's gate, on both Apple rasterisers this machine can offer: a `Geometry` is a
     * subdivided, CPU-projected grid now, and subdividing one under Mercator must move no pixel.
     *
     * Both rasterisers rather than one, and the fixture is built so that neither has an excuse.
     * `measureLargeQuadRasterisation` records `Apple Software Renderer` dropping quads that reach far
     * outside the viewport; this suite's quad is smaller than its viewport for exactly that reason,
     * so what is compared is RenG's two tessellations rather than the driver's clip behaviour.
     */
    @Test fun theGeometrySubdivisionReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG geometry subdivision readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, GEOMETRY_SUBDIVISION_READBACK_PIXELS, GEOMETRY_SUBDIVISION_READBACK_PIXELS)
                binding.scissor(0, 0, GEOMETRY_SUBDIVISION_READBACK_PIXELS, GEOMETRY_SUBDIVISION_READBACK_PIXELS)
                runGeometrySubdivisionReadbackSuite(binding, ShaderDialect.DESKTOP)
            } finally {
                fixture.destroy()
            }
        }
    }

    @Test fun theGeometryBlendReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG geometry blend readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, GEOMETRY_BLEND_READBACK_PIXELS, GEOMETRY_BLEND_READBACK_PIXELS)
                binding.scissor(0, 0, GEOMETRY_BLEND_READBACK_PIXELS, GEOMETRY_BLEND_READBACK_PIXELS)
                runBlocking { runGeometryBlendReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    @Test fun theLayerOrderReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG layer order readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, LAYER_ORDER_READBACK_PIXELS, LAYER_ORDER_READBACK_PIXELS)
                binding.scissor(0, 0, LAYER_ORDER_READBACK_PIXELS, LAYER_ORDER_READBACK_PIXELS)
                runBlocking { runLayerOrderReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /** ADR 0097's gate: a frame's public `Lighting`, on both Apple rasterisers. */
    @Test fun theLightingReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG lighting readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS)
                binding.scissor(0, 0, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS)
                runBlocking { runLightingReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /** ADR 0099's gate: a frame's `Line3D`, on both Apple rasterisers. */
    @Test fun theLine3DReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG line readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)
                binding.scissor(0, 0, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)
                runBlocking { runLine3DReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /** ADR 0115's gate: a minified picture is filtered through its mip chain, on both Apple rasterisers. */
    @Test fun theImageTextureReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG image texture readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, IMAGE_TEXTURE_READBACK_PIXELS, IMAGE_TEXTURE_READBACK_PIXELS)
                binding.scissor(0, 0, IMAGE_TEXTURE_READBACK_PIXELS, IMAGE_TEXTURE_READBACK_PIXELS)
                runBlocking { runImageTextureReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /** ADR 0098's gate: a frame's water mask, specular and tint, on both Apple rasterisers. */
    @Test fun theWaterReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG water readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS)
                binding.scissor(0, 0, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS)
                runBlocking { runWaterReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    @Test fun theBloomReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG bloom readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, BLOOM_READBACK_PIXELS, BLOOM_READBACK_PIXELS)
                binding.scissor(0, 0, BLOOM_READBACK_PIXELS, BLOOM_READBACK_PIXELS)
                runBlocking { runBloomReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }


    @Test fun thePerElementBloomReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG per-element bloom readback: skipped, $glRenderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, BLOOM_PER_ELEMENT_PIXELS, BLOOM_PER_ELEMENT_PIXELS)
                binding.scissor(0, 0, BLOOM_PER_ELEMENT_PIXELS, BLOOM_PER_ELEMENT_PIXELS)
                runBlocking { runBloomPerElementReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /** ADR 0087: a sticker drawn with a consumer fragment program, against the frames it must equal. */
    @Test fun theStickerShaderReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG sticker shader readback: skipped, $glRenderer is unavailable")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, STICKER_SHADER_READBACK_PIXELS, STICKER_SHADER_READBACK_PIXELS)
                binding.scissor(0, 0, STICKER_SHADER_READBACK_PIXELS, STICKER_SHADER_READBACK_PIXELS)
                runBlocking { runStickerShaderReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    @Test fun theStickerOpacityReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { glRenderer ->
            val fixture = CglCoreProfileContext.createOrNull(glRenderer)
            if (fixture == null) {
                println("RenG sticker opacity readback: skipped, $glRenderer is unavailable")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, STICKER_OPACITY_READBACK_PIXELS, STICKER_OPACITY_READBACK_PIXELS)
                binding.scissor(0, 0, STICKER_OPACITY_READBACK_PIXELS, STICKER_OPACITY_READBACK_PIXELS)
                runBlocking { runStickerOpacityReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /** ADR 0095: real 2D external texture sampling, v transform, and both fallback arms. */
    @Test fun theExternalFrameReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG external-frame readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, EXTERNAL_FRAME_READBACK_PIXELS, EXTERNAL_FRAME_READBACK_PIXELS)
                binding.scissor(0, 0, EXTERNAL_FRAME_READBACK_PIXELS, EXTERNAL_FRAME_READBACK_PIXELS)
                runBlocking { runExternalFrameReadbackSuite(binding, fixture.probe) }
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * **Cycle E-terrain task 12's gate, on both Apple rasterisers: terrain through the *public* API.**
     *
     * Tasks 8, 9 and 11 each call `drawGround` and `drawGlobeGround` directly with a hand-built tile
     * list and a DEM texture the test uploaded itself, so all three would go on passing against a
     * build where no `FramePlan` ever reached a DEM at all. This is the first case in the tree that
     * puts a style declaring `terrain` in one end and reads displaced ground pixels out of the other,
     * and it is where the seam between two adjacent displaced tiles is asserted in pixels for the
     * first time. See `runTerrainFrameReadbackSuite` for what each of its four cases discriminates
     * and, more importantly, what it does not claim.
     *
     * Both rasterisers, and the fixture is built so that neither has an excuse: its ground tiles are
     * 512 logical pixels inside a 768-pixel frame rather than the far-off-screen quads
     * `measureLargeQuadRasterisation` records `Apple Software Renderer` dropping, and every claim is
     * either a difference between two frames of the same fixture or a colour-boundary column.
     */
    @Test fun theTerrainFrameReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG terrain frame readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
                binding.scissor(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
                runBlocking { runTerrainFrameReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    @Test fun theGeometryDrapeReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer) ?: return@forEach
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
                binding.scissor(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
                try {
                    runBlocking {
                        runGeometryDrapeReadbackSuite(
                            binding = binding,
                            probe = fixture.probe,
                            dialect = ShaderDialect.DESKTOP,
                            // Both drape on the GPU. The software rasteriser's sin/cos move its globe ground
                            // ~700 px at this zoom and the GPU drape with it (ADR 0117), so there the exact
                            // CPU drape is off the ground and is no reference.
                            expectsGpuDrape = { true },
                            cpuIsTheReference = { mode ->
                                renderer == MacosGlRenderer.DEFAULT || mode == ProjectionMode.MERCATOR
                            },
                        )
                    }
                } catch (failure: AssertionError) {
                    throw AssertionError("$renderer: ${failure.message}", failure)
                }
            } finally {
                fixture.destroy()
            }
        }
    }

    /**
     * **Cycle E-terrain task 19's gate, on both Apple rasterisers: everything a frame anchors to the
     * ground, over real relief, through the public API.**
     *
     * Wave 2 gave a placement, a `Geometry` and a label a height off the terrain in three separate
     * tasks; this is the only place the three are drawn against one fixture, beside the negative that
     * makes them mean anything -- a style declaring no terrain, where a `GROUND_RELATIVE` altitude must
     * read back byte for byte as an `ABSOLUTE` one. See `runGroundAnchorReadbackSuite` for what each of
     * its five cases discriminates, what it adds over `runTerrainFrameReadbackSuite`'s own anchor
     * cases, and what it does not claim.
     *
     * Both rasterisers, on the terrain frame suite's own terms: the fixture's claims are counts of a
     * content colour over a ground colour, not the far-off-screen quad shape `measureLargeQuadRasterisation`
     * records `Apple Software Renderer` dropping. The one case whose evidence is a ten-pixel glyph cell
     * gates itself on `measureGlyphQuadRasterisation` and stands down out loud where the driver will
     * not place one.
     */
    @Test fun theGroundAnchorReadbackSuitePassesOnBothAppleRasterisers() {
        listOf(MacosGlRenderer.DEFAULT, MacosGlRenderer.SOFTWARE).forEach { renderer ->
            val fixture = CglCoreProfileContext.createOrNull(renderer)
            if (fixture == null) {
                println("RenG ground anchor readback: skipped, $renderer is unavailable on this machine")
                return@forEach
            }
            try {
                val binding = bindOrFail()
                binding.viewport(0, 0, GROUND_ANCHOR_READBACK_PIXELS, GROUND_ANCHOR_READBACK_PIXELS)
                binding.scissor(0, 0, GROUND_ANCHOR_READBACK_PIXELS, GROUND_ANCHOR_READBACK_PIXELS)
                runBlocking { runGroundAnchorReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
            } finally {
                fixture.destroy()
            }
        }
    }

    private fun runReadbackOn(renderer: MacosGlRenderer) {
        val fixture = CglCoreProfileContext.createOrNull(renderer)
        if (fixture == null) {
            println("RenG basemap readback: skipped, $renderer is unavailable on this machine")
            return
        }
        try {
            val binding = bindOrFail()
            println(
                "RenG basemap readback driver: requested=$renderer " +
                    "GL_RENDERER=${binding.getString(GL_RENDERER)} " +
                    "GL_VERSION=${binding.getString(GL_VERSION)}",
            )
            binding.viewport(0, 0, BASEMAP_READBACK_PIXELS, BASEMAP_READBACK_PIXELS)
            binding.scissor(0, 0, BASEMAP_READBACK_PIXELS, BASEMAP_READBACK_PIXELS)
            runBlocking { runBasemapReadbackSuite(binding, fixture.probe, ShaderDialect.DESKTOP) }
        } finally {
            fixture.destroy()
        }
    }

    private fun bindOrFail(): GlBinding = when (val result = openPlatformGlBinding()) {
        is GlBindingResult.Bound -> result.binding
        is GlBindingResult.Unsupported -> throw AssertionError("the platform GL binding must bind on macOS")
    }
}
