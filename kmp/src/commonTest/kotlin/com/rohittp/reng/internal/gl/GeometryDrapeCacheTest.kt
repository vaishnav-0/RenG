package com.rohittp.reng.internal.gl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GeometryDrapeCacheTest {
    @Test fun abandonmentDropsNewMeshesAndGrownOutputsButKeepsEarlierMeshes() {
        val binding = RecordingGlBinding()
        val programs = GlProgramCache()
        val cache = GeometryDrapeCache(maximumMeshBytes = 384)
        val bounds = GeometryMercatorBounds(0.0, 1.0, 0.0, 1.0, 0.0, 0.0)
        val firstKey = DrapeMeshKey(0.0, 1.0, 0.0, 1.0, 1, 0L, 0, 2)
        val nextKey = firstKey.copy(unwrappedX = 1L)
        try {
            cache.beginFrame()
            val earlier = assertNotNull(cache.mesh(binding, firstKey, bounds))
            val output = cache.output(binding, 80)
            cache.beginFrame()
            assertSame(earlier, cache.mesh(binding, firstKey, bounds))
            val untrusted = assertNotNull(cache.mesh(binding, nextKey, bounds))
            assertEquals(output, cache.output(binding, 4096), "grow an existing output in the abandoned pass")
            cache.abandonFrame(binding)
            assertEquals(0, cache.partsThisFrame)
            assertEquals(1L, cache.abandonedFrames)
            assertTrue(untrusted.vertexBuffer in binding.deletedNames && untrusted.indexBuffer in binding.deletedNames)
            assertTrue(output in binding.deletedNames)
            assertTrue(earlier.vertexBuffer !in binding.deletedNames && earlier.indexBuffer !in binding.deletedNames)

            cache.beginFrame()
            assertSame(earlier, cache.mesh(binding, firstKey, bounds))
            val rebuilt = assertNotNull(cache.mesh(binding, nextKey, bounds), "discarded mesh bytes no longer claim cache capacity")
            assertTrue(rebuilt.vertexBuffer != untrusted.vertexBuffer)
            assertEquals(3L, cache.buildCount)
            val beforeAllocation = binding.log.count { it.startsWith("bufferData(0x8C8E,") }
            val replacement = cache.output(binding, 4096)
            assertTrue(replacement != output)
            assertEquals(beforeAllocation + 1, binding.log.count { it.startsWith("bufferData(0x8C8E,") })
        } finally {
            cache.delete(binding, programs)
        }
    }

    @Test fun feedbackObjectIsReusedDeletedOnReleaseAndOnlyForgottenOnContextLoss() {
        val binding = RecordingGlBinding()
        val cache = GeometryDrapeCache()
        val programs = GlProgramCache()
        cache.bindFeedback(binding)
        val firstBind = binding.log.last()
        cache.bindFeedback(binding)
        assertEquals(firstBind, binding.log.last())
        assertEquals(1, binding.log.count { it == "genTransformFeedbacks(1)" })
        cache.delete(binding, programs)
        assertEquals(1, binding.log.count { it == "deleteTransformFeedbacks(1)" })

        cache.bindFeedback(binding)
        assertTrue(firstBind != binding.log.last(), "release creates a fresh object on reuse")
        cache.forgetContext()
        cache.delete(binding, programs)
        assertEquals(1, binding.log.count { it == "deleteTransformFeedbacks(1)" }, "lost names are never deleted")
        cache.bindFeedback(binding)
        assertEquals(3, binding.log.count { it == "genTransformFeedbacks(1)" })
        cache.delete(binding, programs)
        assertEquals(2, binding.log.count { it == "deleteTransformFeedbacks(1)" })
    }

    @Test fun aContextWithoutFeedbackObjectsCapturesIntoTheDefaultObject() {
        val binding = RecordingGlBinding()
        val cache = GeometryDrapeCache()
        cache.ownsFeedbackObject = false
        cache.bindFeedback(binding)
        assertTrue(binding.log.none { it.startsWith("genTransformFeedbacks") || it.startsWith("bindTransformFeedback") })
        cache.delete(binding, GlProgramCache())
        assertTrue(binding.log.none { it.startsWith("deleteTransformFeedbacks") })
    }
}
