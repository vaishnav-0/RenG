package com.rohittp.reng.internal.gl

import com.rohittp.reng.BASEMAP_READBACK_PIXELS
import com.rohittp.reng.GROUND_CULL_READBACK_PIXELS
import com.rohittp.reng.GLOBE_GROUND_READBACK_PIXELS
import com.rohittp.reng.LATITUDE_PROBE_PIXELS
import com.rohittp.reng.MODEL_READBACK_PIXELS
import com.rohittp.reng.runBasemapReadbackSuite
import com.rohittp.reng.DEPTH_READBACK_PIXELS
import com.rohittp.reng.DISPLACEMENT_READBACK_PIXELS
import com.rohittp.reng.SHADING_READBACK_PIXELS
import com.rohittp.reng.runGroundCullReadbackSuite
import com.rohittp.reng.runGroundDepthReadback
import com.rohittp.reng.runGroundDisplacementReadback
import com.rohittp.reng.runGroundShadingReadback
import com.rohittp.reng.GEOMETRY_SUBDIVISION_READBACK_PIXELS
import com.rohittp.reng.runGeometrySubdivisionReadbackSuite
import com.rohittp.reng.GEOMETRY_BLEND_READBACK_PIXELS
import com.rohittp.reng.runGeometryBlendReadbackSuite
import com.rohittp.reng.LAYER_ORDER_READBACK_PIXELS
import com.rohittp.reng.runLayerOrderReadbackSuite
import com.rohittp.reng.LIGHTING_READBACK_PIXELS
import com.rohittp.reng.WATER_READBACK_PIXELS
import com.rohittp.reng.runLightingReadbackSuite
import com.rohittp.reng.LINE_READBACK_PIXELS
import com.rohittp.reng.runLine3DReadbackSuite
import com.rohittp.reng.runWaterReadbackSuite
import com.rohittp.reng.BLOOM_READBACK_PIXELS
import com.rohittp.reng.runBloomReadbackSuite
import com.rohittp.reng.runBloomPerElementReadbackSuite
import com.rohittp.reng.BLOOM_PER_ELEMENT_PIXELS
import com.rohittp.reng.STICKER_OPACITY_READBACK_PIXELS
import com.rohittp.reng.runStickerOpacityReadbackSuite
import com.rohittp.reng.STICKER_SHADER_READBACK_PIXELS
import com.rohittp.reng.runStickerShaderReadbackSuite
import com.rohittp.reng.GLOBE_FRAME_READBACK_PIXELS
import com.rohittp.reng.runGlobeFrameReadbackSuite
import com.rohittp.reng.TERRAIN_FRAME_READBACK_PIXELS
import com.rohittp.reng.runGlobeGroundReadbackSuite
import com.rohittp.reng.ProjectionMode
import com.rohittp.reng.runGeometryDrapeReadbackSuite
import com.rohittp.reng.runTerrainFrameReadbackSuite
import com.rohittp.reng.runLatitudePrecisionProbeSuite
import com.rohittp.reng.runVertexTextureFetchProbeSuite
import com.rohittp.reng.runModelReadbackSuite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Android's half of the GL gate, and the only place `AndroidGlBinding` is executed at all. It shipped
 * in every release from `0.2.0` without a single one of its entry points ever running — not on a
 * device, not on an emulator, not in CI — because `kmp/src` had no device test source set. It has one
 * now (ADR 0032), and this is what runs in it.
 *
 * The shape is `LinuxGlConformanceTest`'s, with two differences that are facts about the platform
 * rather than choices. There is only one dialect: an Android EGL context is GLES, so there is no
 * `DESKTOP` half to pair with and no same-binary two-dialect case. And the cross-dialect link runs
 * for real — `CrossDialectLinkPolicy.SKIP_ON_LINUX_MESA_LINK_SEGFAULT` exists for one Mesa
 * `libgallium` bug and must not travel to a driver that does not have it.
 *
 * Every suite this calls lives in `commonTest`, in one copy, reached through the explicit
 * `dependsOn(commonTest)` edge `kmp/build.gradle.kts` declares.
 */
class AndroidGlConformanceTest {

    /**
     * Reports the driver rather than asserting a particular one. Which GPU an instrumented run lands
     * on is a property of the attached device, and a suite that names one would be a suite that only
     * one phone can pass; the emulator's ANGLE-over-SwiftShader stack and Adreno both have to be
     * legible here. What *is* asserted is the contract RenG's dialect detection depends on: this is
     * an ES 3 context.
     */
    @Test fun theDriverIdentifiesItselfAsAnEs3Context() {
        withCurrentContext { binding ->
            val subpixelBits = IntArray(1)
            binding.getIntegerv(GL_SUBPIXEL_BITS, subpixelBits)
            val maxTextureSize = IntArray(1)
            binding.getIntegerv(GL_MAX_TEXTURE_SIZE, maxTextureSize)
            val extensions = readExtensionNames(binding)
            println(
                "RenG Android GL driver: GL_RENDERER=${binding.getString(GL_RENDERER)} " +
                    "GL_VENDOR=${binding.getString(GL_VENDOR)} " +
                    "GL_VERSION=${binding.getString(GL_VERSION)} " +
                    "GL_SHADING_LANGUAGE_VERSION=${binding.getString(GL_SHADING_LANGUAGE_VERSION)} " +
                    "GL_SUBPIXEL_BITS=${subpixelBits[0]} GL_MAX_TEXTURE_SIZE=${maxTextureSize[0]} " +
                    "extensions=${extensions.size}",
            )
            assertTrue(
                binding.getString(GL_VERSION).orEmpty().startsWith("OpenGL ES 3"),
                "an EGL_CONTEXT_CLIENT_VERSION=3 context must report OpenGL ES 3.x",
            )
        }
    }

    /**
     * `openPlatformGlBinding()` returns `Bound(AndroidGlBinding)` unconditionally, exactly as the iOS
     * binding does, so a green `Bound` proves nothing on its own. `adoptRenderContext` is what drives
     * the binding — version, renderer, extension set, three `GL_MAX_*` limits — and requires a clean
     * error flag afterwards, so a mis-declared entry point surfaces here as a rejection rather than
     * as a silent wrong answer somewhere later.
     */
    @Test fun everyRosterEntryPointResolvesOnThisDriver() {
        assertEquals(102, GlEntryPoint.entries.size)
        withCurrentContext { binding ->
            val adoption = adoptRenderContext(binding)
            val adopted = adoption as? RenderContextAdoption.Adopted
                ?: throw AssertionError("adoption rejected: $adoption")
            println(
                "RenG Android adopted: dialect=${adopted.profile.dialect} " +
                    "renderer=${adopted.profile.rendererName} version=${adopted.profile.version} " +
                    "maxTextureSize=${adopted.profile.maxTextureSize} " +
                    "maxColorAttachments=${adopted.profile.maxColorAttachments} " +
                    "maxCombinedTextureImageUnits=${adopted.profile.maxCombinedTextureImageUnits}",
            )
            assertEquals(ShaderDialect.GLES, adopted.profile.dialect)
        }
    }

    /** ADR 0095's device-only compile gate for `samplerExternalOES`. */
    @Test fun theExternalOesStickerProgramCompilesWhenTheDriverAdvertisesIt() {
        withCurrentContext { binding ->
            if (EXTERNAL_OES_EXTENSION_NAME !in readExtensionNames(binding)) {
                println(
                    "RenG external-OES compile: skipped because the driver does not advertise " +
                        EXTERNAL_OES_EXTENSION_NAME,
                )
                return@withCurrentContext
            }
            val cache = GlProgramCache()
            val pipeline = when (val result = createStickerPipeline(binding, ShaderDialect.GLES, cache)) {
                is StickerPipelineResult.Created -> result.pipeline
                is StickerPipelineResult.Failed -> throw AssertionError("plain sticker pipeline failed: $result")
            }
            try {
                assertNotNull(
                    ensureExternalOesStickerProgram(binding, ShaderDialect.GLES, cache, pipeline),
                    "an advertised $EXTERNAL_OES_EXTENSION_NAME must compile the built-in OES variant",
                )
            } finally {
                deleteStickerPipeline(binding, cache, pipeline)
            }
        }
    }

    @Test fun theSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, CONFORMANCE_SURFACE_PIXELS, CONFORMANCE_SURFACE_PIXELS)
            binding.scissor(0, 0, CONFORMANCE_SURFACE_PIXELS, CONFORMANCE_SURFACE_PIXELS)
            val report = runGlConformanceSuite(binding, fixture.probe, ShaderDialect.GLES)
            println(
                "RenG conformance renderer: ${report.rendererName} / ${report.versionText} " +
                    "sl=${report.shadingLanguageVersionText} checks=${report.checks}",
            )
            assertEquals(ShaderDialect.GLES, report.dialect)
            assertEquals(10, report.checks.size)
            assertTrue(report.shadingLanguageVersionText.startsWith("OpenGL ES GLSL ES"))
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle E's gate on Android's driver. This is where the large-off-screen-quad probe runs and
     * prints its verdict: the suite measures the rasteriser and skips exactly the case that cannot
     * survive a driver dropping whole primitives, rather than tolerating a budget into meaning
     * nothing. Reading the printed pixel count is the point — it is how a new GPU vendor gets
     * assessed without anybody editing a tolerance.
     *
     * It also exercises Rentile's Skia on the device, which is the half `androidHostTest` provably
     * cannot do: that JVM looks for `libskiko-macos-arm64.dylib`, a host library the Android AAR was
     * never going to carry.
     */
    @Test fun theBasemapReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, BASEMAP_READBACK_PIXELS, BASEMAP_READBACK_PIXELS)
            binding.scissor(0, 0, BASEMAP_READBACK_PIXELS, BASEMAP_READBACK_PIXELS)
            runBlocking { runBasemapReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle G task 6's gate (ADR 0038) on Android's driver: a globe ground pass removes a back-facing
     * patch, a mercator one keeps it whatever the caller left enabled, and no mercator pixel moves in
     * either winding. See `runGroundCullReadbackSuite` for what each case would survive.
     */
    @Test fun theGroundCullReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, GROUND_CULL_READBACK_PIXELS, GROUND_CULL_READBACK_PIXELS)
            binding.scissor(0, 0, GROUND_CULL_READBACK_PIXELS, GROUND_CULL_READBACK_PIXELS)
            runGroundCullReadbackSuite(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle E-terrain task 8's gate on Android's driver: does a DEM move the ground by the right number of
     * pixels, and does a DEM with no relief leave it exactly alone. `runGroundDisplacementReadback`
     * says what each of its five cases discriminates.
     */
    /**
     * Cycle E-terrain task 11's gate on Android's driver: does terrain shading change a slope's ink, leave
     * ground with no relief byte-identically alone, and change nothing at all when it is off.
     * `runGroundShadingReadback` says what each of its seven cases discriminates.
     */
    @Test fun theGroundShadingReadbackPassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, SHADING_READBACK_PIXELS, SHADING_READBACK_PIXELS)
            binding.scissor(0, 0, SHADING_READBACK_PIXELS, SHADING_READBACK_PIXELS)
            runGroundShadingReadback(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theGroundDisplacementReadbackPassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, DISPLACEMENT_READBACK_PIXELS, DISPLACEMENT_READBACK_PIXELS)
            binding.scissor(0, 0, DISPLACEMENT_READBACK_PIXELS, DISPLACEMENT_READBACK_PIXELS)
            runGroundDisplacementReadback(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    /**
     * **Cycle E-terrain task 9's gate on EGL14: ADR 0039's conditional depth write, in pixels.** A
     * model behind a displaced ground is hidden by it, a model in front of it is not, the ground
     * resolves against itself by depth in both projections, and a frame with **no** terrain still
     * lets a model below its flat ground paint over it -- which is the condition rather than the
     * write, and the half that keeps ADR 0027 intact in the 28 of 34 corpus styles that declare no
     * terrain. `runGroundDepthReadback` says what each of its five cases discriminates.
     */
    @Test fun theGroundDepthReadbackPassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, DEPTH_READBACK_PIXELS, DEPTH_READBACK_PIXELS)
            binding.scissor(0, 0, DEPTH_READBACK_PIXELS, DEPTH_READBACK_PIXELS)
            runGroundDepthReadback(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle G task 9's gate on Android's driver: a `Geometry` is a subdivided, CPU-projected grid now, and
     * subdividing one under Mercator must move no pixel. The suite prints, for whichever rasteriser
     * it lands on, how far each granularity moves the frame the four-corner strip of `0.3.0` drew.
     */
    @Test fun theGeometrySubdivisionReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, GEOMETRY_SUBDIVISION_READBACK_PIXELS, GEOMETRY_SUBDIVISION_READBACK_PIXELS)
            binding.scissor(0, 0, GEOMETRY_SUBDIVISION_READBACK_PIXELS, GEOMETRY_SUBDIVISION_READBACK_PIXELS)
            runGeometrySubdivisionReadbackSuite(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theGeometryBlendReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, GEOMETRY_BLEND_READBACK_PIXELS, GEOMETRY_BLEND_READBACK_PIXELS)
            binding.scissor(0, 0, GEOMETRY_BLEND_READBACK_PIXELS, GEOMETRY_BLEND_READBACK_PIXELS)
            runBlocking { runGeometryBlendReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theLayerOrderReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, LAYER_ORDER_READBACK_PIXELS, LAYER_ORDER_READBACK_PIXELS)
            binding.scissor(0, 0, LAYER_ORDER_READBACK_PIXELS, LAYER_ORDER_READBACK_PIXELS)
            runBlocking { runLayerOrderReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theLightingReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS)
            binding.scissor(0, 0, LIGHTING_READBACK_PIXELS, LIGHTING_READBACK_PIXELS)
            runBlocking { runLightingReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theLine3DReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)
            binding.scissor(0, 0, LINE_READBACK_PIXELS, LINE_READBACK_PIXELS)
            runBlocking { runLine3DReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theWaterReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS)
            binding.scissor(0, 0, WATER_READBACK_PIXELS, WATER_READBACK_PIXELS)
            runBlocking { runWaterReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theBloomReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, BLOOM_READBACK_PIXELS, BLOOM_READBACK_PIXELS)
            binding.scissor(0, 0, BLOOM_READBACK_PIXELS, BLOOM_READBACK_PIXELS)
            runBlocking { runBloomReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }


    @Test fun thePerElementBloomReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, BLOOM_PER_ELEMENT_PIXELS, BLOOM_PER_ELEMENT_PIXELS)
            binding.scissor(0, 0, BLOOM_PER_ELEMENT_PIXELS, BLOOM_PER_ELEMENT_PIXELS)
            runBlocking { runBloomPerElementReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    @Test fun theStickerOpacityReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, STICKER_OPACITY_READBACK_PIXELS, STICKER_OPACITY_READBACK_PIXELS)
            binding.scissor(0, 0, STICKER_OPACITY_READBACK_PIXELS, STICKER_OPACITY_READBACK_PIXELS)
            runBlocking { runStickerOpacityReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    /** ADR 0087: a sticker drawn with a consumer fragment program, against the frames it must equal. */
    @Test fun theStickerShaderReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, STICKER_SHADER_READBACK_PIXELS, STICKER_SHADER_READBACK_PIXELS)
            binding.scissor(0, 0, STICKER_SHADER_READBACK_PIXELS, STICKER_SHADER_READBACK_PIXELS)
            runBlocking { runStickerShaderReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle G task 7's gate on Android's driver: the globe ground's own geometry, its seams and the
     * granularity the camera implies. Manual, like everything in this source set (ADR 0033).
     */
    @Test fun theGlobeGroundReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, GLOBE_GROUND_READBACK_PIXELS, GLOBE_GROUND_READBACK_PIXELS)
            binding.scissor(0, 0, GLOBE_GROUND_READBACK_PIXELS, GLOBE_GROUND_READBACK_PIXELS)
            runGlobeGroundReadbackSuite(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle G task 12's gate on Android's driver: a `ProjectionMode.GLOBE` frame through the
     * **public** API. Manual, like everything in this source set (ADR 0033).
     *
     * Whether the cross-mode case's Mercator ground-coverage assertion runs or stands down here is a
     * measurement rather than a prediction: the suite opens with `measureLargeQuadRasterisation` and
     * prints what this driver does with a quad that reaches far outside the viewport. On the only
     * two Android rasterisers RenG has ever met — an Adreno 830 and an ANGLE-over-Vulkan-over-
     * SwiftShader emulator — the equivalent probe reported zero disagreeing pixels, so the
     * expectation is that nothing stands down; a run that does is worth reading rather than working
     * around.
     */
    @Test fun theGlobeFrameReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, GLOBE_FRAME_READBACK_PIXELS, GLOBE_FRAME_READBACK_PIXELS)
            binding.scissor(0, 0, GLOBE_FRAME_READBACK_PIXELS, GLOBE_FRAME_READBACK_PIXELS)
            runBlocking { runGlobeFrameReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    /**
     * **Cycle E-terrain task 12's gate on Android's driver: terrain through the *public* API.**
     * Manual, like everything in this source set (ADR 0033).
     *
     * A vertex texture fetch is the mechanism the whole cycle rests on, and Android is the family
     * `VertexTextureFetchProbe` was wired for and has never run against a real GPU. This suite is the
     * end-to-end consequence of that probe: a style declaring `terrain` in one end, displaced ground
     * pixels out of the other, with the seam between two adjacent displaced tiles asserted in pixels.
     *
     * See `runTerrainFrameReadbackSuite` for what each of its four cases discriminates.
     */
    @Test fun theTerrainFrameReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
            binding.scissor(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
            runBlocking { runTerrainFrameReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    /**
     * The GPU drape of ground-relative geometry on a phone GPU: its self-check must accept both
     * programs, and Mercator must then match the CPU drape. A refusal fails the path case, which names
     * the projection, rather than passing quietly on the CPU fallback.
     */
    @Test fun theGeometryDrapeReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
            binding.scissor(0, 0, TERRAIN_FRAME_READBACK_PIXELS, TERRAIN_FRAME_READBACK_PIXELS)
            runBlocking {
                runGeometryDrapeReadbackSuite(
                    binding = binding,
                    probe = fixture.probe,
                    dialect = ShaderDialect.GLES,
                    expectsGpuDrape = { true },
                    // Mali-G615's sin/cos are ~1e-5 off, which moves this zoom-13 globe ground ~7 px; the
                    // GPU drape moves with it (it paints 100%), while the exact CPU drape paints 49% because
                    // it is partly under that ground (ADR 0117). The CPU is no reference for this globe.
                    cpuIsTheReference = { mode -> mode == ProjectionMode.MERCATOR },
                )
            }
        } finally {
            fixture.destroy()
        }
    }

    /**
     * Cycle G task 11's probe on Android's driver — the one target where it could answer the
     * question that started the cycle, and where nothing has ever run it.
     *
     * MapLibre's 200-300 metre latitude error was measured on **Mali-G610/G710**. RenG's only Android
     * device evidence is an Adreno 830, the family that was fine, and this source set is manual
     * (ADR 0033), so no Mali number exists anywhere in this project. Whoever first runs this against
     * a Mali should record the printed line: it is the measurement the whole latitude spike could not
     * make.
     */
    @Test fun theLatitudePrecisionProbePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, LATITUDE_PROBE_PIXELS, LATITUDE_PROBE_PIXELS)
            binding.scissor(0, 0, LATITUDE_PROBE_PIXELS, LATITUDE_PROBE_PIXELS)
            runLatitudePrecisionProbeSuite(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    /**
     * E-terrain preflight: can a vertex shader read a DEM on EGL14 pbuffer?
     *
     * The cycle's architecture turns on the answer, because it decides between uploading a DEM once
     * per tile and re-baking a vertex buffer whenever the granularity moves. See the probe's own
     * KDoc for why the advertised unit count is not the measurement.
     */
    @Test fun theVertexTextureFetchProbePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, LATITUDE_PROBE_PIXELS, LATITUDE_PROBE_PIXELS)
            binding.scissor(0, 0, LATITUDE_PROBE_PIXELS, LATITUDE_PROBE_PIXELS)
            runVertexTextureFetchProbeSuite(binding, ShaderDialect.GLES)
        } finally {
            fixture.destroy()
        }
    }

    /** Cycle F-2's gate on Android's driver: a GLB drawn through the public API and read back. */
    @Test fun theModelReadbackSuitePassesOnARealEsContext() {
        val fixture = PbufferEglContext.create()
        try {
            val binding = bindOrFail()
            binding.viewport(0, 0, MODEL_READBACK_PIXELS, MODEL_READBACK_PIXELS)
            binding.scissor(0, 0, MODEL_READBACK_PIXELS, MODEL_READBACK_PIXELS)
            runBlocking { runModelReadbackSuite(binding, fixture.probe, ShaderDialect.GLES) }
        } finally {
            fixture.destroy()
        }
    }

    private fun bindOrFail(): GlBinding = when (val result = openPlatformGlBinding()) {
        is GlBindingResult.Bound -> result.binding
        is GlBindingResult.Unsupported ->
            throw AssertionError("every roster entry point must resolve on this driver: ${result.failure}")
    }

    private fun withCurrentContext(body: (GlBinding) -> Unit) {
        val fixture = PbufferEglContext.create()
        try {
            body(bindOrFail())
        } finally {
            fixture.destroy()
        }
    }
}

/** `GL_SUBPIXEL_BITS`, which separates a hardware rasteriser (4) from a software one (10). */
private const val GL_SUBPIXEL_BITS: Int = 0x0D50
