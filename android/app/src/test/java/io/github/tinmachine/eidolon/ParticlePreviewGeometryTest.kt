package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParticlePreviewGeometryTest {
    @Test
    fun previewStartsWithOnlyTheWindowAndEndsWithCollapsedParticlesBehindIt() {
        val geometry = ParticlePreviewGeometry()
        val firstParticle = geometry.vertexCount - 3 * ParticlePreviewGeometry.COUNT
        assertTrue(geometry.indices.all { it in 0 until geometry.vertexCount })
        assertTrue(geometry.positions.take(firstParticle * 3).any { it != 0f })
        assertTrue(geometry.positions.drop(firstParticle * 3).all { it == 0f })

        geometry.disperse(.5f)
        assertTrue(geometry.positions.take(firstParticle * 3).all { it == 0f })
        for (index in firstParticle until geometry.vertexCount step 3) {
            val offset = 3 * index
            assertTrue(geometry.positions[offset + 2] in 0.01f..0.20f)
            assertTrue(geometry.positions[offset] < geometry.positions[offset + 6])
        }

        geometry.disperse(1f)
        for (index in firstParticle until geometry.vertexCount step 3) {
            val offset = 3 * index
            assertTrue(geometry.positions[offset + 2] in .05f..0.20f)
            for (axis in 0..2) {
                assertEquals(geometry.positions[offset + axis], geometry.positions[offset + 3 + axis], 0f)
                assertEquals(geometry.positions[offset + axis], geometry.positions[offset + 6 + axis], 0f)
            }
        }
    }
}
