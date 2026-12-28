package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class HorizonDualTest {

    @Test fun cropScaleIsOneWhenLevel() {
        assertEquals(1f, HorizonMath.cropScale(1080, 1920, 0f), 0.0001f)
        assertEquals(1f, HorizonMath.cropScale(1920, 1080, 0f), 0.0001f)
    }

    @Test fun cropScaleCoversRotatedCorners() {
        // For every roll, the rotated output corners must stay inside the
        // source rectangle scaled by cropScale (no black corners).
        for ((w, h) in listOf(1080 to 1920, 1920 to 1080, 1080 to 1440, 720 to 1280)) {
            for (roll in listOf(5f, 10f, 20f, 30f, -30f, 45f, 90f, 135f, 180f, 270f, 360f)) {
                val s = HorizonMath.cropScale(w, h, roll)
                val rad = Math.toRadians(kotlin.math.abs(roll).toDouble())
                val cornerX = (w / 2.0) * cos(rad) + (h / 2.0) * sin(rad)
                val cornerY = (w / 2.0) * sin(rad) + (h / 2.0) * cos(rad)
                assertTrue("x w=$w h=$h roll=$roll", cornerX <= s * w / 2.0 + 0.01)
                assertTrue("y w=$w h=$h roll=$roll", cornerY <= s * h / 2.0 + 0.01)
                assertTrue(s >= 1f)
            }
        }
    }

    @Test fun cropScaleGrowsWithRollToInscribedMaximum() {
        val s10 = HorizonMath.cropScale(1080, 1920, 10f)
        val s20 = HorizonMath.cropScale(1080, 1920, 20f)
        val s30 = HorizonMath.cropScale(1080, 1920, 30f)
        assertTrue(s10 < s20 && s20 < s30)
        // The per-angle crop keeps growing past 30 degrees to the inscribed
        // maximum near 60 degrees in 9:16, then is periodic.
        val inscribed = HorizonMath.inscribedCropScaleForAspect(1080f / 1920f)
        assertTrue(HorizonMath.cropScale(1080, 1920, 45f) > s30)
        assertTrue(HorizonMath.cropScale(1080, 1920, 60.6f) <= inscribed + 0.001f)
        assertEquals(
            HorizonMath.cropScale(1080, 1920, 90f),
            HorizonMath.cropScale(1080, 1920, 270f), 0.0001f
        )
        assertEquals(1f, HorizonMath.cropScale(1080, 1920, 360f), 0.0001f)
    }

    @Test fun clampRollRespectsLimitAndFullTurnPassesThrough() {
        assertEquals(80f, HorizonMath.clampRoll(80f), 0.0001f)
        assertEquals(-10f, HorizonMath.clampRoll(-80f, 10f), 0.0001f)
        assertEquals(0f, HorizonMath.clampRoll(Float.NaN), 0.0001f)
        assertEquals(30f, HorizonMath.clampRoll(80f, 30f), 0.0001f)
        // 360-degree setting: unwrapped roll is never saturated, either way.
        for (roll in listOf(-360f, -270f, -180f, -90f, 90f, 180f, 270f, 360f, 540f)) {
            assertEquals(roll, HorizonMath.clampRoll(roll, 360f), 0.0001f)
        }
    }

    @Test fun unwrapRollAccumulatesCompleteTurnBothWays() {
        // Normalized samples through a full clockwise turn, seam included.
        var unwrapped = 0f
        var roll = 0f
        while (roll <= 360f) {
            unwrapped = HorizonMath.unwrapRoll(unwrapped, HorizonMath.normalizeDeg(roll))
            assertEquals(roll, unwrapped, 0.001f)
            roll += 5f
        }
        // And counter-clockwise back through upside-down to -360.
        unwrapped = 0f
        roll = 0f
        while (roll >= -360f) {
            unwrapped = HorizonMath.unwrapRoll(unwrapped, HorizonMath.normalizeDeg(roll))
            assertEquals(roll, unwrapped, 0.001f)
            roll -= 5f
        }
        assertEquals(181f, HorizonMath.unwrapRoll(179f, -179f), 0.001f)
        assertEquals(-181f, HorizonMath.unwrapRoll(-179f, 179f), 0.001f)
    }

    @Test fun smoothRollUnwrappedNeverSnapsAtSeamOrBuckets() {
        // Smoothing a continuous turn in 5-degree steps stays continuous at
        // 45/90/180/270 and converges to the full 360, never jumping back.
        var smoothed = 0f
        var previous = 0f
        var roll = 0f
        while (roll <= 360f) {
            repeat(20) {
                smoothed = HorizonMath.smoothRollUnwrapped(smoothed, roll, 0.35f)
            }
            assertTrue("roll=$roll smoothed=$smoothed", smoothed >= previous - 0.001f)
            assertEquals(roll, smoothed, 0.01f)
            previous = smoothed
            roll += 5f
        }
        assertEquals(180f, HorizonMath.smoothRollUnwrapped(179f, -179f, 0.5f), 0.001f)
        assertEquals(269.5f, HorizonMath.smoothRollUnwrapped(269f, -90f, 0.5f), 0.001f)
    }

    @Test fun rollFromUpVectorSignConvention() {
        // Upright.
        assertEquals(0f, HorizonMath.rollFromUpVector(0f, 1f, 0f)!!, 0.001f)
        // Clockwise roll by theta: up = (-sin, cos, 0) -> +theta.
        val theta = Math.toRadians(20.0)
        val roll = HorizonMath.rollFromUpVector(
            (-sin(theta)).toFloat(), cos(theta).toFloat(), 0f
        )!!
        assertEquals(20f, roll, 0.01f)
        // Counter-clockwise gives the opposite sign.
        val rollCcw = HorizonMath.rollFromUpVector(
            sin(theta).toFloat(), cos(theta).toFloat(), 0f
        )!!
        assertEquals(-20f, rollCcw, 0.01f)
    }

    @Test fun rollIsNullNearZenith() {
        assertNull(HorizonMath.rollFromUpVector(0.01f, 0.02f, 0.999f))
        assertNull(HorizonMath.rollFromUpVector(0.01f, -0.02f, -0.999f))
        assertNull(HorizonMath.rollFromUpVector(Float.NaN, 1f, 0f))
    }

    @Test fun rollRelativeToBucketHandlesLandscape() {
        assertEquals(0f, HorizonMath.rollRelativeToBucket(90f), 0.001f)
        assertEquals(10f, HorizonMath.rollRelativeToBucket(100f), 0.001f)
        assertEquals(-10f, HorizonMath.rollRelativeToBucket(-100f), 0.001f)
        assertEquals(0f, HorizonMath.rollRelativeToBucket(180f), 0.001f)
        assertEquals(15f, HorizonMath.rollRelativeToBucket(15f), 0.001f)
    }

    @Test fun smoothRollTakesShortWayAcrossSeam() {
        val smoothed = HorizonMath.smoothRoll(179f, -179f, 0.5f)
        assertEquals(180f, kotlin.math.abs(smoothed), 0.01f)
        assertEquals(5f, HorizonMath.smoothRoll(0f, 10f, 0.5f), 0.001f)
    }

    @Test fun pipRectStaysInsideFrameForEveryCornerAndSize() {
        for ((w, h) in listOf(1080 to 1920, 720 to 1280, 1080 to 1440)) {
            for (corner in DualPipCorner.entries) {
                for (size in DualPipSize.entries) {
                    val rect = DualPipLayout.pipRect(w, h, corner, size)
                    assertTrue(rect.left >= 0 && rect.top >= 0)
                    assertTrue(rect.right <= w && rect.bottom <= h)
                    assertTrue(rect.width > 0 && rect.height > 0)
                }
            }
        }
    }

    @Test fun pipRectCornerPositions() {
        val tl = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_LEFT, DualPipSize.MEDIUM)
        val tr = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        val bl = DualPipLayout.pipRect(1080, 1920, DualPipCorner.BOTTOM_LEFT, DualPipSize.MEDIUM)
        val br = DualPipLayout.pipRect(1080, 1920, DualPipCorner.BOTTOM_RIGHT, DualPipSize.MEDIUM)
        assertEquals(tl.top, tr.top)
        assertEquals(bl.bottom, br.bottom)
        assertTrue(tl.left < tr.left)
        assertTrue(tl.top < bl.top)
        // Same normalized layout at recorder and preview sizes.
        val preview = DualPipLayout.pipRect(540, 960, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        assertEquals(
            tr.left.toFloat() / 1080f, preview.left.toFloat() / 540f, 0.01f
        )
    }

    @Test fun pipSizeOrdering() {
        val small = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.SMALL)
        val medium = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        val large = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.LARGE)
        assertTrue(small.width < medium.width && medium.width < large.width)
    }

    @Test fun swapFlipsMainCamera() {
        assertTrue(DualPipLayout.mainIsFrontAfterSwap(false))
        assertTrue(!DualPipLayout.mainIsFrontAfterSwap(true))
        // Swapping twice returns to the original layout.
        assertEquals(false, DualPipLayout.mainIsFrontAfterSwap(
            DualPipLayout.mainIsFrontAfterSwap(false)))
    }

    @Test fun dualRecordSizeIsCappedAt1080p() {
        assertEquals(1080 to 1920, DualPipLayout.cappedRecordSize(2160))
        assertEquals(1080 to 1920, DualPipLayout.cappedRecordSize(1080))
        assertEquals(720 to 1280, DualPipLayout.cappedRecordSize(720))
    }

    @Test fun photoTimerOptionsAndNormalize() {
        assertEquals(listOf(0, 3, 5, 10), PhotoTimer.OPTIONS)
        assertEquals(0, PhotoTimer.normalize(0))
        assertEquals(0, PhotoTimer.normalize(-5))
        assertEquals(3, PhotoTimer.normalize(3))
        assertEquals(3, PhotoTimer.normalize(4))
        assertEquals(5, PhotoTimer.normalize(7))
        assertEquals(10, PhotoTimer.normalize(30))
        assertTrue(PhotoTimer.isValid(5))
        assertTrue(!PhotoTimer.isValid(7))
    }

    @Test fun photoTimerAppliesToPhotoAndPortraitOnly() {
        assertEquals(5, PhotoTimer.effectiveSeconds(CaptureMode.PHOTO, 5))
        assertEquals(10, PhotoTimer.effectiveSeconds(CaptureMode.PORTRAIT, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.VIDEO, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.HORIZON_LOCK, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.DUAL_RECORDING, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.NIGHT, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.PHOTO, 0))
    }

    @Test fun photoTimerCountdownSequence() {
        assertEquals(listOf(3, 2, 1), PhotoTimer.countdownSequence(3))
        assertEquals((10 downTo 1).toList(), PhotoTimer.countdownSequence(10))
        assertEquals(emptyList<Int>(), PhotoTimer.countdownSequence(0))
    }

    @Test fun fixedCropScaleIsConstantAcrossAngles() {
        // The 1.8.0 zoom pumping: crop followed the current roll. The fixed
        // pre-crop depends only on aspect + maximum angle, so it is the same
        // value at every roll and covers the crop each single angle needs.
        for ((w, h) in listOf(1080 to 1920, 1920 to 1080, 1080 to 1440, 720 to 1280)) {
            for (maxRoll in listOf(10f, 20f, 30f, 360f)) {
                val fixed = HorizonMath.fixedCropScale(w, h, maxRoll)
                assertEquals(
                    fixed,
                    HorizonMath.fixedCropScaleForAspect(w.toFloat() / h, maxRoll),
                    0.0001f
                )
                var roll = -360f
                while (roll <= 360f) {
                    // Same fixed value whatever the current angle is...
                    assertEquals(fixed, HorizonMath.fixedCropScale(w, h, maxRoll), 0f)
                    // ...and it always covers the clamped correction.
                    val needed = HorizonMath.cropScale(
                        w, h, HorizonMath.clampRoll(roll, maxRoll)
                    )
                    assertTrue("w=$w h=$h max=$maxRoll roll=$roll", fixed >= needed - 0.0001f)
                    roll += 2.5f
                }
            }
        }
        // Smaller maximum angle = permanently wider frame; 0 = no crop.
        assertTrue(
            HorizonMath.fixedCropScale(1080, 1920, 10f) <
                HorizonMath.fixedCropScale(1080, 1920, 30f)
        )
        assertEquals(1f, HorizonMath.fixedCropScale(1080, 1920, 0f), 0.0001f)
        // Full turn uses the constant inscribed crop, about 2.04x in 9:16:
        // the declared field-of-view / effective-resolution trade-off.
        assertEquals(
            HorizonMath.inscribedCropScaleForAspect(1080f / 1920f),
            HorizonMath.fixedCropScale(1080, 1920, 360f), 0.0001f
        )
        assertEquals(2.04f, HorizonMath.fixedCropScale(1080, 1920, 360f), 0.01f)
        assertEquals(
            HorizonMath.fixedCropScale(1080, 1920, 360f),
            HorizonMath.fixedCropScale(1920, 1080, 360f), 0.0001f
        )
    }

    /**
     * Simulates the vertex-shader sampling transform end to end and returns
     * the physical angle (degrees from vertical, clockwise positive) at
     * which a feature at the top centre of the uncorrected frame appears.
     * Screen coords are centred, x right / y up, in half-frame units; the
     * aTex quad mapping per rotation matches GlVideoPipeline.texBufs.
     */
    private fun simulatedContentAngleDeg(
        width: Int, height: Int, rotationDeg: Int, rollDeg: Float, shaderAspect: Float
    ): Double {
        fun toTex(x: Double, y: Double): Pair<Double, Double> = when (rotationDeg) {
            90 -> -y to x
            180 -> -x to -y
            270 -> y to -x
            else -> x to y
        }
        fun fromTex(x: Double, y: Double): Pair<Double, Double> = when (rotationDeg) {
            90 -> y to -x
            180 -> -x to -y
            270 -> -y to x
            else -> x to y
        }
        // Content position p0 sampled at screen point p: f(p0) = R(roll) f(p)
        // with the shader aspect correction around the rotation.
        fun contentPos(px: Double, py: Double): Pair<Double, Double> {
            var (tx, ty) = toTex(px, py)
            tx *= shaderAspect
            val rad = Math.toRadians(rollDeg.toDouble())
            val rx = cos(rad) * tx - sin(rad) * ty
            val ry = sin(rad) * tx + cos(rad) * ty
            return fromTex(rx / shaderAspect, ry)
        }
        // Invert the 2x2 map to find where the top-centre feature (0,1) lands.
        val (ax, ay) = contentPos(1.0, 0.0)
        val (bx, by) = contentPos(0.0, 1.0)
        val det = ax * by - bx * ay
        val px = (0.0 * by - bx * 1.0) / det
        val py = (ax * 1.0 - 0.0 * ay) / det
        return Math.toDegrees(kotlin.math.atan2(px * width, py * height))
    }

    @Test fun shaderAspectMakesCorrectionEqualRollAtEveryQuadRotation() {
        // 1.8.0 field report: badge at -30 degrees, wardrobe still tilted
        // with the phone. The plain aspect at 90/270 quad rotation (rear
        // camera portrait) corrected only ~7 of the 30 degrees; the
        // reciprocal aspect corrects exactly the roll, levelling the frame.
        for ((w, h) in listOf(1080 to 2336, 1080 to 1920, 720 to 1280)) {
            val aspect = w.toFloat() / h
            for (rotation in listOf(0, 90, 180, 270)) {
                for (roll in listOf(-30f, -15f, 20f, 30f, 90f, 180f, 270f)) {
                    val angle = simulatedContentAngleDeg(
                        w, h, rotation, roll,
                        HorizonMath.shaderAspectForRotation(aspect, rotation)
                    )
                    // Content rotates by the roll: a scene tilted by -roll
                    // (phone rolled by roll) ends up level.
                    // atan2 reports the equivalent normalized angle.
                    assertEquals(
                        "w=$w h=$h rot=$rotation roll=$roll",
                        HorizonMath.normalizeDeg(roll).toDouble(), angle, 0.01
                    )
                }
            }
            // The old plain aspect at 90 degrees really was ineffective.
            val old = simulatedContentAngleDeg(w, h, 90, -30f, aspect)
            assertTrue("old correction was compressed: $old", kotlin.math.abs(old) < 15.0)
        }
        assertEquals(2f, HorizonMath.shaderAspectForRotation(0.5f, 90), 0.0001f)
        assertEquals(0.5f, HorizonMath.shaderAspectForRotation(0.5f, 0), 0.0001f)
        assertEquals(1f, HorizonMath.shaderAspectForRotation(0f, 90), 0.0001f)
    }

    @Test fun rollForLockedOrientationNeverFlipsBucket() {
        // Portrait-locked base: landscape reads as ~90 and saturates at the
        // clamp instead of snapping the correction from +30 to -30.
        assertEquals(0f, HorizonMath.rollForLockedOrientation(0f), 0.001f)
        assertEquals(20f, HorizonMath.rollForLockedOrientation(20f), 0.001f)
        assertEquals(44f, HorizonMath.rollForLockedOrientation(44f), 0.001f)
        assertEquals(46f, HorizonMath.rollForLockedOrientation(46f), 0.001f)
        assertEquals(90f, HorizonMath.rollForLockedOrientation(90f), 0.001f)
        assertEquals(-90f, HorizonMath.rollForLockedOrientation(-90f), 0.001f)
        assertEquals(
            30f,
            HorizonMath.clampRoll(HorizonMath.rollForLockedOrientation(90f), 30f),
            0.001f
        )
        // At the 360-degree setting landscape/upside-down correct in full.
        assertEquals(
            90f,
            HorizonMath.clampRoll(HorizonMath.rollForLockedOrientation(90f), 360f),
            0.001f
        )
        assertEquals(
            180f,
            HorizonMath.clampRoll(HorizonMath.rollForLockedOrientation(180f), 360f),
            0.001f
        )
        // Continuous across the old 45-degree bucket boundary.
        val before = HorizonMath.clampRoll(HorizonMath.rollForLockedOrientation(44f), 360f)
        val after = HorizonMath.clampRoll(HorizonMath.rollForLockedOrientation(46f), 360f)
        assertEquals(2f, after - before, 0.001f)
    }

    private fun dualLenses() = listOf(
        CameraLens("uw", 0.5f, "Wide angle", LensType.ULTRAWIDE, 2.0f, 0f),
        CameraLens("wide", 1.0f, "Main", LensType.WIDE, 6.0f, 0f),
        CameraLens("tele", 3.0f, "Telephoto", LensType.TELEPHOTO, 18.0f, 0f)
    )

    @Test fun dualStartCandidatesGuaranteedOnlyLogicalFirst() {
        // Start opens guaranteed concurrent IDs only, concurrent logical
        // (native switching) first, then widest physical sensor. An
        // unlisted ultra-wide is never a start candidate: opening it next
        // to the front camera is what broke concurrency in the field.
        val candidates = DualLensRouting.startCandidates(
            displayZoom = 0.5f,
            lenses = dualLenses(),
            concurrentRearIds = setOf("wide", "logical"),
            logicalOptions = listOf(
                DualLensRouting.LogicalOption("logical", 0.5f, 10f, concurrent = true),
                DualLensRouting.LogicalOption("hidden", 0.5f, 8f, concurrent = false)
            )
        )
        assertEquals(listOf("logical", "wide"), candidates.map { it.cameraId })
        assertTrue(candidates.all { it.guaranteed })
        assertEquals(0.5f, candidates[0].zoomRatio, 0.001f)
        assertTrue(candidates[0].reachable)
        // Main sensor alone cannot show 0.5x: honest unreachable flag.
        assertTrue(!candidates[1].reachable)
    }

    @Test fun dualStartCandidatesWidestPhysicalFirstForArtificialSwitch() {
        // No concurrent logical: widest guaranteed sensor first, so every
        // longer lens is reachable by artificial crop zoom in session.
        val candidates = DualLensRouting.startCandidates(
            1f, dualLenses(), setOf("uw", "wide", "tele"), emptyList()
        )
        assertEquals(listOf("uw", "wide", "tele"), candidates.map { it.cameraId })
        assertEquals(2f, candidates[0].zoomRatio, 0.001f)
        assertTrue(candidates[0].reachable)
    }

    @Test fun dualInSessionNeverReopensRearDevice() {
        // Whatever lens is requested, the route stays on the open rear
        // device: native ratio on a logical camera, artificial crop zoom
        // on a physical sensor. No unguaranteed physical attempt.
        val options = listOf(
            DualLensRouting.LogicalOption("logical", 0.5f, 10f, concurrent = true)
        )
        for ((zoom, ratio) in listOf(0.5f to 0.5f, 1f to 1f, 3f to 3f, 6f to 6f)) {
            val route = DualLensRouting.route(
                zoom, dualLenses(), "logical", setOf("logical", "wide"), options
            )
            assertTrue(route is DualLensRouting.Route.Logical)
            assertEquals("logical", route!!.cameraId)
            assertEquals(ratio, route.zoomRatio, 0.001f)
            assertTrue(route.reachable)
        }
        // Open on the ultra-wide sensor: 1x and 3x are artificial crop
        // zoom on the same device, sessions untouched.
        for ((zoom, ratio) in listOf(0.5f to 1f, 1f to 2f, 3f to 6f)) {
            val route = DualLensRouting.route(
                zoom, dualLenses(), "uw", setOf("uw", "wide"), emptyList()
            )
            assertTrue(route is DualLensRouting.Route.Artificial)
            assertEquals("uw", route!!.cameraId)
            assertEquals(ratio, route.zoomRatio, 0.001f)
            assertTrue(route.reachable)
        }
        // Open on main, ultra-wide requested, no concurrent logical route:
        // stay put and say unreachable instead of reopening the ultra-wide.
        val blocked = DualLensRouting.route(
            0.5f, dualLenses(), "wide", setOf("wide"),
            listOf(DualLensRouting.LogicalOption("logical", 1f, 10f, concurrent = true))
        )
        assertTrue(blocked is DualLensRouting.Route.Artificial)
        assertEquals("wide", blocked!!.cameraId)
        assertTrue(!blocked.reachable)
    }

    @Test fun dualFallbackOnlyConcurrentLogical() {
        val fallback = DualLensRouting.fallbackAfterPhysicalFailure(
            0.5f,
            listOf(
                DualLensRouting.LogicalOption("hidden", 0.5f, 8f, concurrent = false),
                DualLensRouting.LogicalOption("logical", 0.55f, 10f, concurrent = true)
            )
        )
        assertEquals("logical", fallback!!.cameraId)
        assertTrue(fallback.guaranteed)
        // Unlisted logical alone is never a fallback.
        assertNull(
            DualLensRouting.fallbackAfterPhysicalFailure(
                0.5f,
                listOf(DualLensRouting.LogicalOption("hidden", 0.5f, 8f, false))
            )
        )
    }

    @Test fun dualZoomInsidePhysicalLensAndTargetLens() {
        assertEquals("uw", DualLensRouting.targetLens(dualLenses(), 0.5f)!!.id)
        assertEquals("uw", DualLensRouting.targetLens(dualLenses(), 0.9f)!!.id)
        assertEquals("wide", DualLensRouting.targetLens(dualLenses(), 1f)!!.id)
        assertEquals("tele", DualLensRouting.targetLens(dualLenses(), 3f)!!.id)
        val route = DualLensRouting.route(
            0.75f, dualLenses(), "uw", setOf("uw", "wide"), emptyList()
        )
        assertEquals("uw", route!!.cameraId)
        assertEquals(1.5f, route.zoomRatio, 0.001f)
    }

    @Test fun dualRouteWithoutLensesUsesLogical() {
        val route = DualLensRouting.route(
            0.5f, emptyList(), null, setOf("logical"),
            listOf(DualLensRouting.LogicalOption("logical", 0.5f, 10f, true))
        )
        assertTrue(route is DualLensRouting.Route.Logical)
        assertEquals(0.5f, route!!.zoomRatio, 0.001f)
        assertNull(DualLensRouting.route(1f, emptyList(), null, emptySet(), emptyList()))
    }

    @Test fun videoLikeModes() {
        assertTrue(CaptureMode.VIDEO.isVideoLike)
        assertTrue(CaptureMode.HORIZON_LOCK.isVideoLike)
        assertTrue(CaptureMode.DUAL_RECORDING.isVideoLike)
        assertTrue(!CaptureMode.PHOTO.isVideoLike)
        assertTrue(!CaptureMode.LIVE.isVideoLike)
    }

    @Test fun dualMainRearCandidatesOnlyMain1x() {
        // Physical main first, then concurrent logical pinned at 1.0.
        // Ultra-wide/tele are never Dual candidates, listed or not.
        val candidates = DualTransitionLogic.mainRearCandidates(
            lenses = dualLenses(),
            concurrentRearIds = setOf("uw", "wide", "tele", "logical"),
            logicalOptions = listOf(
                DualLensRouting.LogicalOption("logical", 0.5f, 10f, concurrent = true),
                DualLensRouting.LogicalOption("hidden", 0.5f, 8f, concurrent = false)
            )
        )
        assertEquals(listOf("wide", "logical"), candidates.map { it.cameraId })
        assertTrue(candidates.all { it.zoomRatio == 1f && it.guaranteed && it.reachable })
        // No concurrent main/logical route: no Dual start candidate at all,
        // rather than opening the ultra-wide or tele instead.
        assertTrue(
            DualTransitionLogic.mainRearCandidates(
                dualLenses(), setOf("uw", "tele"), emptyList()
            ).isEmpty()
        )
        // Logical-only concurrent set still gives the main 1x view.
        val logicalOnly = DualTransitionLogic.mainRearCandidates(
            dualLenses(), setOf("logical"),
            listOf(DualLensRouting.LogicalOption("logical", 1f, 8f, true))
        )
        assertEquals(listOf("logical"), logicalOnly.map { it.cameraId })
        assertEquals(1f, logicalOnly[0].zoomRatio, 0.001f)
    }

    @Test fun dualRetryOnlyTransientRefusalsWithBackoff() {
        assertTrue(DualTransitionLogic.shouldRetry(DualTransitionLogic.OpenFailure.IN_USE))
        assertTrue(DualTransitionLogic.shouldRetry(DualTransitionLogic.OpenFailure.DISCONNECTED))
        assertTrue(!DualTransitionLogic.shouldRetry(DualTransitionLogic.OpenFailure.CONFIGURE_FAILED))
        assertTrue(!DualTransitionLogic.shouldRetry(DualTransitionLogic.OpenFailure.OTHER))
        assertTrue(!DualTransitionLogic.shouldRetry(null))
        assertEquals(listOf(250L, 500L, 1_000L, 2_000L), DualTransitionLogic.retryDelaysMs)
        assertEquals(5, DualTransitionLogic.maxRounds)
        assertEquals(0L, DualTransitionLogic.delayBeforeRound(0))
        assertEquals(250L, DualTransitionLogic.delayBeforeRound(1))
        assertEquals(2_000L, DualTransitionLogic.delayBeforeRound(4))
    }

    @Test fun dualStartAttemptsCoverSizeAndOpenOrder() {
        // Every round tries 1080p then 720p, rear-first then front-first:
        // serialized transition + awaited cleanup happens between tries in
        // the engine, so no attempt overlaps a partial previous session.
        assertEquals(
            listOf(
                Triple(1920, 1080, false), Triple(1920, 1080, true),
                Triple(1280, 720, false), Triple(1280, 720, true)
            ),
            DualTransitionLogic.attemptsPerRound.map {
                Triple(it.maxWidth, it.maxHeight, it.frontFirst)
            }
        )
    }

    @Test fun dualFocusTapTargetsFullscreenCamera() {
        // Rear main: centre tap focuses rear, coords unchanged.
        val rear = DualPipLayout.focusTarget(
            0.5f, 0.5f, mainIsFront = false,
            DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM
        )
        assertFalse(rear.isFront)
        assertFalse(rear.inPip)
        assertEquals(0.5f, rear.nx, 0.001f)
        // Front main (swapped): centre tap focuses front, un-mirrored.
        val front = DualPipLayout.focusTarget(
            0.25f, 0.5f, mainIsFront = true,
            DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM
        )
        assertTrue(front.isFront)
        assertFalse(front.inPip)
        assertEquals(0.75f, front.nx, 0.001f)
    }

    @Test fun dualFocusTapInsidePipTargetsPipCameraRemapped() {
        val rect = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        val cx = (rect.left + rect.width / 2f) / 1080f
        val cy = (rect.top + rect.height / 2f) / 1920f
        // Rear main, front PiP: PiP centre focuses front at its centre.
        val pipFront = DualPipLayout.focusTarget(
            cx, cy, mainIsFront = false, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM
        )
        assertTrue(pipFront.inPip)
        assertTrue(pipFront.isFront)
        assertEquals(0.5f, pipFront.nx, 0.01f)
        assertEquals(0.5f, pipFront.ny, 0.01f)
        // Swapped: PiP is rear, same tap focuses rear.
        val pipRear = DualPipLayout.focusTarget(
            cx, cy, mainIsFront = true, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM
        )
        assertTrue(pipRear.inPip)
        assertFalse(pipRear.isFront)
        assertEquals(0.5f, pipRear.nx, 0.01f)
    }
}
