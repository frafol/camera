package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveMultiCameraTest {

    private fun lens(
        id: String,
        factor: Float,
        listed: Boolean = false,
        physicalChild: Boolean = false,
        parent: String? = null,
        facing: AdaptiveFacing = AdaptiveFacing.BACK,
        yuvSizes: List<AdaptiveStreamSize> = listOf(AdaptiveStreamSize(1920, 1080)),
        privateSizes: List<AdaptiveStreamSize> = emptyList(),
        jpegSizes: List<AdaptiveStreamSize> = emptyList()
    ) = AdaptiveLensCandidate(
        id = id,
        factor = factor,
        logicalParentId = parent,
        listed = listed,
        openable = listed,
        physicalChild = physicalChild,
        facing = facing,
        streamCapabilities = listOf(
            AdaptiveStreamCapability(AdaptiveOutputType.YUV_420_888, sizes = yuvSizes),
            AdaptiveStreamCapability(AdaptiveOutputType.PRIVATE, sizes = privateSizes),
            AdaptiveStreamCapability(AdaptiveOutputType.JPEG, sizes = jpegSizes)
        )
    )

    private fun logicalParent(id: String, childIds: List<String>) =
        AdaptiveLensCandidate(
            id = id,
            listed = true,
            openable = true,
            facing = AdaptiveFacing.BACK,
            isLogicalMultiCamera = true,
            physicalCameraIds = childIds
        )

    /** Ultra-wide/wide/tele as physical children of logical "0", plus front "1". */
    private fun logicalCandidates(): List<AdaptiveLensCandidate> = listOf(
        logicalParent("0", listOf("2", "3", "4")),
        lens("2", 0.6f, physicalChild = true, parent = "0"),
        lens("3", 1.0f, physicalChild = true, parent = "0"),
        lens("4", 3.0f, physicalChild = true, parent = "0"),
        lens("1", 1.0f, listed = true, facing = AdaptiveFacing.FRONT)
    )

    @Test
    fun logicalPhysicalIsNeverPlannedStabilityFirst() {
        val plan = AdaptiveMultiCamera.plan(
            candidates = logicalCandidates(),
            concurrentSets = emptyList(),
            originalCameraId = "0",
            displayZoom = 1.0f
        )
        assertTrue(plan.attempts.none {
            it.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL
        })
        assertTrue(plan.attempts.all { it.lensIds.size <= 2 })
        assertEquals("3", plan.desiredLensId)
    }

    @Test
    fun twoLensLogicalYieldsSinglePairWithoutDuplicateAllGroup() {
        val candidates = listOf(
            logicalParent("0", listOf("2", "3")),
            lens("2", 0.6f, physicalChild = true, parent = "0"),
            lens("3", 1.0f, physicalChild = true, parent = "0")
        )
        val plan = AdaptiveMultiCamera.plan(candidates, originalCameraId = "0")
        assertTrue(plan.attempts.none {
            it.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL
        })
        assertEquals(AdaptiveStrategy.ORIGINAL_FALLBACK, plan.attempts.last().strategy)
    }

    @Test
    fun unlistedLogicalParentIsNotAttempted() {
        val candidates = listOf(
            logicalParent("0", listOf("2", "3")).copy(listed = false, openable = false),
            lens("2", 0.6f, physicalChild = true, parent = "0"),
            lens("3", 1.0f, physicalChild = true, parent = "0")
        )
        val plan = AdaptiveMultiCamera.plan(candidates, originalCameraId = "9")
        assertEquals(
            listOf(AdaptiveStrategy.ORIGINAL_FALLBACK),
            plan.attempts.map { it.strategy }
        )
    }

    @Test
    fun concurrentOnlyForDeclaredRearRearSets() {
        val candidates = listOf(
            lens("10", 0.6f, listed = true),
            lens("11", 1.0f, listed = true),
            lens("12", 3.0f, listed = true),
            lens("13", 1.0f, listed = true, facing = AdaptiveFacing.FRONT)
        )
        // Declared: wide+tele rear pair and a front+rear set. Ultra-wide is
        // in no declared set, so no all-lenses and no ultra-wide pair.
        val plan = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("11", "12"), setOf("11", "13")),
            originalCameraId = "11"
        )
        val concurrent = plan.attemptsFor(AdaptiveStrategy.CONCURRENT_INDEPENDENT)
        assertEquals(1, concurrent.size)
        assertEquals(listOf("11", "12"), concurrent.single().openCameraIds)
        assertEquals(AdaptiveStrategy.ORIGINAL_FALLBACK, plan.attempts.last().strategy)
    }

    @Test
    fun concurrentPairsOnlyWhenOneDeclaredSetCoversEveryRearLens() {
        val candidates = listOf(
            lens("10", 0.6f, listed = true),
            lens("11", 1.0f, listed = true),
            lens("12", 3.0f, listed = true)
        )
        val plan = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("10", "11", "12")),
            originalCameraId = "11"
        )
        val concurrent = plan.attemptsFor(AdaptiveStrategy.CONCURRENT_INDEPENDENT)
        assertEquals(
            listOf(listOf("10", "11"), listOf("11", "12")),
            concurrent.map { it.lensIds }
        )
    }

    @Test
    fun concurrentBeatsLogicalWhenBothExist() {
        val candidates = logicalCandidates() + listOf(
            lens("10", 0.6f, listed = true),
            lens("11", 1.0f, listed = true)
        )
        val plan = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("10", "11")),
            originalCameraId = "0"
        )
        // Concurrent PRIVATE is the field-proven path; logical
        // YUV (cached green) is only a later fallback.
        assertEquals(
            AdaptiveStrategy.CONCURRENT_INDEPENDENT,
            plan.attempts.first().strategy
        )
        assertTrue(
            plan.attempts.none {
                it.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL
            }
        )
    }

    @Test
    fun adjacentGroupsAreFactorOrderedRegardlessOfInputOrder() {
        val groups = AdaptiveMultiCamera.adjacentGroups(
            listOf(lens("t", 3f), lens("u", 0.6f), lens("w", 1f), lens("t2", 10f))
        )
        assertEquals(
            listOf(
                listOf("u", "w"),
                listOf("w", "t"),
                listOf("t", "t2")
            ),
            groups.map { group -> group.map { it.id } }
        )
        assertTrue(AdaptiveMultiCamera.adjacentGroups(listOf(lens("w", 1f))).isEmpty())
        assertTrue(AdaptiveMultiCamera.adjacentGroups(emptyList()).isEmpty())
    }

    @Test
    fun desiredLensUsesHysteresisOnTheWayDownOnly() {
        val candidates = logicalCandidates()
        // Crossing up switches exactly at the factor.
        assertEquals("4", AdaptiveMultiCamera.desiredLens(candidates, 3.0f, "3")?.id)
        assertEquals("3", AdaptiveMultiCamera.desiredLens(candidates, 1.0f, "2")?.id)
        // Hovering just below the active factor stays on the active lens.
        assertEquals("4", AdaptiveMultiCamera.desiredLens(candidates, 2.95f, "4")?.id)
        // Dropping clearly below (3.0 * 0.97 = 2.91) switches down.
        assertEquals("3", AdaptiveMultiCamera.desiredLens(candidates, 2.9f, "4")?.id)
        // Below every factor the widest lens is desired.
        assertEquals("2", AdaptiveMultiCamera.desiredLens(candidates, 0.5f, "3")?.id)
        assertNull(AdaptiveMultiCamera.desiredLens(emptyList(), 1f, null))
        assertEquals(
            2,
            AdaptiveMultiCamera.desiredLensIndex(listOf(0.6f, 1f, 3f), 2.95f, 2)
        )
        assertEquals(-1, AdaptiveMultiCamera.desiredLensIndex(emptyList(), 1f, 0))
    }

    @Test
    fun sortedRearLensesMergesStandaloneAndPhysicalSightings() {
        val candidates = listOf(
            lens("3", 1.0f, listed = true),
            lens("3", 1.0f, physicalChild = true, parent = "0"),
            lens("2", 0.6f, physicalChild = true, parent = "0"),
            lens("1", 1.0f, listed = true, facing = AdaptiveFacing.FRONT),
            lens("5", 0f, physicalChild = true, parent = "0") // unknown factor
        )
        val sorted = AdaptiveMultiCamera.sortedRearLenses(candidates)
        assertEquals(listOf("2", "3"), sorted.map { it.id })
        // Physical-child identity kept, listed/openable merged in.
        assertTrue(sorted[1].physicalChild)
        assertTrue(sorted[1].listed)
        assertTrue(sorted[1].openable)
        assertEquals("0", sorted[1].logicalParentId)
    }

    @Test
    fun preferredCommonOutputPrefersPrivateThenYuvThenJpeg() {
        val size = AdaptiveStreamSize(1280, 720)
        val yuvGroup = listOf(
            lens("a", 0.6f, yuvSizes = listOf(size), privateSizes = listOf(size)),
            lens("b", 1f, yuvSizes = listOf(size), privateSizes = listOf(size))
        )
        assertEquals(
            AdaptiveOutputType.PRIVATE,
            AdaptiveMultiCamera.preferredCommonOutput(yuvGroup)?.outputType
        )

        val privateGroup = listOf(
            lens("a", 0.6f, yuvSizes = listOf(AdaptiveStreamSize(640, 480)),
                privateSizes = listOf(size), jpegSizes = listOf(size)),
            lens("b", 1f, yuvSizes = listOf(AdaptiveStreamSize(800, 600)),
                privateSizes = listOf(size), jpegSizes = listOf(size))
        )
        val preferred = AdaptiveMultiCamera.preferredCommonOutput(privateGroup)
        assertEquals(AdaptiveOutputType.PRIVATE, preferred?.outputType)
        assertTrue(preferred!!.equalSizeAvailable)
        assertEquals(size, preferred.largestSize)

        val noCommon = listOf(
            lens("a", 0.6f, yuvSizes = listOf(AdaptiveStreamSize(640, 480))),
            lens("b", 1f, yuvSizes = listOf(AdaptiveStreamSize(800, 600)))
        )
        assertNull(AdaptiveMultiCamera.preferredCommonOutput(noCommon))
        assertFalse(
            AdaptiveMultiCamera.commonOutput(noCommon, AdaptiveOutputType.YUV_420_888)
                .equalSizeAvailable
        )
    }

    @Test
    fun concurrentSetKindDistinguishesRearRearFromFrontRear() {
        val candidates = logicalCandidates() +
            lens("10", 1f, listed = true)
        assertEquals(
            AdaptiveConcurrentKind.REAR_REAR,
            AdaptiveMultiCamera.classifyConcurrentSet(setOf("2", "3"), candidates)
        )
        assertEquals(
            AdaptiveConcurrentKind.FRONT_REAR,
            AdaptiveMultiCamera.classifyConcurrentSet(setOf("1", "10"), candidates)
        )
        assertEquals(
            AdaptiveConcurrentKind.OTHER,
            AdaptiveMultiCamera.classifyConcurrentSet(setOf("10", "missing"), candidates)
        )
        assertTrue(
            AdaptiveMultiCamera.isDeclaredConcurrent(
                listOf("11", "12"), listOf(setOf("10", "11", "12"))
            )
        )
        assertFalse(
            AdaptiveMultiCamera.isDeclaredConcurrent(
                listOf("11", "13"), listOf(setOf("10", "11", "12"))
            )
        )
        assertFalse(
            AdaptiveMultiCamera.isDeclaredConcurrent(listOf("11"), listOf(setOf("11")))
        )
    }

    @Test
    fun coalescingKeepsOnlyLatestDestinationAndDropsObsolete() {
        val requests = listOf(
            AdaptiveDestination("wide", 1f, generation = 1),
            AdaptiveDestination("tele", 3f, generation = 2),
            AdaptiveDestination("ultra", 0.6f, generation = 3)
        )
        assertEquals("ultra", AdaptiveMultiCamera.latestDestination(requests)?.lensId)
        assertTrue(AdaptiveMultiCamera.isObsolete(2, 3))
        assertFalse(AdaptiveMultiCamera.isObsolete(3, 3))
        assertTrue(AdaptiveMultiCamera.isCurrentGeneration(3, 3))

        assertEquals(
            AdaptiveCoalesceDecision.OBSOLETE,
            AdaptiveMultiCamera.coalesceDecision(
                "wide", requests[1], latestGeneration = 3,
                switchInFlight = false, immediate = true
            )
        )
        assertEquals(
            AdaptiveCoalesceDecision.COALESCE_LATEST,
            AdaptiveMultiCamera.coalesceDecision(
                "wide", requests[2], latestGeneration = 3,
                switchInFlight = false, immediate = false
            )
        )
        assertEquals(
            AdaptiveCoalesceDecision.PENDING_LATEST,
            AdaptiveMultiCamera.coalesceDecision(
                "wide", requests[2], latestGeneration = 3,
                switchInFlight = true, immediate = false
            )
        )
        assertEquals(
            AdaptiveCoalesceDecision.EXECUTE_LATEST,
            AdaptiveMultiCamera.coalesceDecision(
                "wide", requests[2], latestGeneration = 3,
                switchInFlight = false, immediate = true
            )
        )
        assertEquals(
            AdaptiveCoalesceDecision.ALREADY_ACTIVE,
            AdaptiveMultiCamera.coalesceDecision(
                "ultra", requests[2], latestGeneration = 3,
                switchInFlight = false, immediate = false
            )
        )
        // Gesture returning to the active lens opens nothing after the window.
        assertNull(
            AdaptiveMultiCamera.destinationAfterWindow(
                "wide", AdaptiveDestination("wide", 1.2f, generation = 4)
            )
        )
        assertEquals(
            "tele",
            AdaptiveMultiCamera.destinationAfterWindow(
                "wide", AdaptiveDestination("tele", 3f, generation = 4)
            )?.lensId
        )
        assertTrue(AdaptiveMultiCamera.shouldRestartCoalesceWindow(true, "wide", "tele"))
        assertFalse(AdaptiveMultiCamera.shouldRestartCoalesceWindow(true, "tele", "tele"))
        assertFalse(AdaptiveMultiCamera.shouldRestartCoalesceWindow(false, "wide", "tele"))
    }

    @Test
    fun failureClassificationSeparatesTemporaryFromDeterministic() {
        // CameraAccessException reason codes.
        assertEquals(
            AdaptiveFailureClass.TEMPORARY,
            AdaptiveMultiCamera.failureReasonForCameraAccessCode(4).failureClass // in use
        )
        assertEquals(
            AdaptiveFailureReason.MAX_CAMERAS_IN_USE,
            AdaptiveMultiCamera.failureReasonForCameraAccessCode(5)
        )
        assertEquals(
            AdaptiveFailureReason.CAMERA_DISCONNECTED,
            AdaptiveMultiCamera.failureReasonForCameraAccessCode(2)
        )
        assertEquals(
            AdaptiveFailureClass.TEMPORARY,
            AdaptiveMultiCamera.failureReasonForCameraAccessCode(999).failureClass
        )
        assertEquals(
            AdaptiveFailureClass.DETERMINISTIC,
            AdaptiveMultiCamera.classifyFailure(
                AdaptiveFailureReason.SESSION_CONFIGURATION_FAILED
            )
        )
        assertEquals(
            AdaptiveFailureClass.DETERMINISTIC,
            AdaptiveMultiCamera.failureReasonForThrowable(
                IllegalArgumentException("bad size")
            ).failureClass
        )
        assertEquals(
            AdaptiveFailureClass.DETERMINISTIC,
            AdaptiveMultiCamera.failureReasonForThrowable(
                SecurityException("no permission")
            ).failureClass
        )
        assertEquals(
            AdaptiveFailureClass.TEMPORARY,
            AdaptiveMultiCamera.failureReasonForThrowable(
                IllegalStateException("not ready")
            ).failureClass
        )
        // No frame / below-target fps from a configured group are
        // remembered for this build+app version until explicit Retry.
        assertEquals(
            AdaptiveFailureClass.DETERMINISTIC,
            AdaptiveMultiCamera.classifyFailure(AdaptiveFailureReason.NO_FRAME)
        )
        assertEquals(
            AdaptiveFailureClass.DETERMINISTIC,
            AdaptiveMultiCamera.classifyFailure(
                AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET
            )
        )
    }

    private fun cacheKey(
        fingerprint: String = "build/abc",
        ids: List<String> = listOf("3", "2")
    ) = AdaptiveCacheKey.create(
        fingerprint = fingerprint,
        appVersion = "1.12.3",
        apiLevel = 34,
        cameraIds = ids,
        mode = "logical_physical",
        resolution = AdaptiveStreamSize(1920, 1080),
        fps = 30,
        outputType = AdaptiveOutputType.YUV_420_888
    )

    @Test
    fun cacheKeyNormalisesPairOrderAndIncludesEveryDiscriminator() {
        assertEquals(cacheKey(ids = listOf("2", "3")).encode(), cacheKey().encode())
        assertTrue(cacheKey().encode().startsWith("v2|"))
        assertTrue(cacheKey().encode().contains("build/abc"))
        assertTrue(cacheKey().encode().contains("1.12.3"))
        assertTrue(cacheKey().encode().contains("34"))
        assertTrue(cacheKey().encode().contains("LOGICAL_PHYSICAL"))
        assertTrue(cacheKey().encode().contains("1920x1080"))
        assertTrue(cacheKey().encode().contains("30"))
        assertTrue(cacheKey().encode().contains("YUV_420_888"))
        assertFalse(cacheKey(fingerprint = "build/def").encode() == cacheKey().encode())
        assertFalse(cacheKey(ids = listOf("2", "4")).encode() == cacheKey().encode())
    }

    @Test
    fun cacheEntryRoundTripsThroughEncoding() {
        val entry = AdaptiveCacheEntry(
            key = cacheKey(fingerprint = "fp|with,separators%and\nnewline"),
            outcome = AdaptiveCacheOutcome.FAILURE,
            failureReason = AdaptiveFailureReason.SESSION_CONFIGURATION_FAILED,
            recordedAtMs = 1234L,
            expiresAtMs = null
        )
        assertEquals(entry, AdaptiveCacheEntry.decode(entry.encode()))
        assertNull(AdaptiveCacheEntry.decode("not an entry"))
        assertNull(AdaptiveCacheEntry.decode(""))
        // v1 entries describe the old all-sensors-streaming schema:
        // they must not block the visible-target schema.
        assertNull(
            AdaptiveCacheEntry.decode(
                entry.encode().replaceFirst("v2|", "v1|")
            )
        )
    }

    @Test
    fun temporaryFailuresExpireAndAreNeverPersisted() {
        val cache = AdaptiveAttemptCache(temporaryFailureTtlMs = 1000L)
        val key = cacheKey()
        cache.recordFailure(key, AdaptiveFailureReason.CAMERA_IN_USE, nowMs = 0L)
        assertEquals(
            AdaptiveCacheDecision.SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY,
            cache.decisionFor(key, nowMs = 500L)
        )
        // After the TTL the same attempt is retried, not remembered forever.
        assertEquals(AdaptiveCacheDecision.ATTEMPT, cache.decisionFor(key, nowMs = 1000L))
        assertNull(cache.entryFor(key, nowMs = 1000L))

        cache.recordFailure(key, AdaptiveFailureReason.TIMEOUT, nowMs = 2000L)
        assertTrue(cache.exportPersistent(nowMs = 2100L).isEmpty())
        val entry = cache.entryFor(key, nowMs = 2100L)!!
        assertFalse(AdaptiveMultiCamera.shouldPersist(entry))

        // Even a hand-crafted persistent store cannot resurrect one.
        val restored = AdaptiveAttemptCache()
        assertEquals(0, restored.importPersistent(listOf(entry.encode()), nowMs = 2100L))
        assertEquals(AdaptiveCacheDecision.ATTEMPT, restored.decisionFor(key, 2100L))
    }

    @Test
    fun deterministicFailuresAndSuccessesPersistAcrossImport() {
        val cache = AdaptiveAttemptCache()
        val failedKey = cacheKey(ids = listOf("2", "3"))
        val successKey = cacheKey(ids = listOf("3", "4"))
        cache.recordFailure(
            failedKey, AdaptiveFailureReason.STREAM_CONFIGURATION_UNSUPPORTED, nowMs = 0L
        )
        cache.recordSuccess(successKey, nowMs = 0L)
        assertEquals(
            AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE,
            cache.decisionFor(failedKey, nowMs = 10_000_000L)
        )
        assertEquals(
            AdaptiveCacheDecision.USE_CACHED_SUCCESS,
            cache.decisionFor(successKey, nowMs = 10_000_000L)
        )

        val restored = AdaptiveAttemptCache()
        assertEquals(2, restored.importPersistent(cache.exportPersistent(0L), nowMs = 1L))
        assertEquals(
            AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE,
            restored.decisionFor(failedKey, nowMs = 2L)
        )
        assertEquals(
            AdaptiveCacheDecision.USE_CACHED_SUCCESS,
            restored.decisionFor(successKey, nowMs = 2L)
        )
        // A different build fingerprint is a different key: retry there.
        assertEquals(
            AdaptiveCacheDecision.ATTEMPT,
            restored.decisionFor(cacheKey(fingerprint = "build/new"), nowMs = 2L)
        )
    }

    @Test
    fun cacheEvictsLeastRecentlyRecordedBeyondCapacity() {
        val cache = AdaptiveAttemptCache(maxEntries = 2)
        cache.recordSuccess(cacheKey(ids = listOf("a")), nowMs = 0L)
        cache.recordSuccess(cacheKey(ids = listOf("b")), nowMs = 1L)
        cache.recordSuccess(cacheKey(ids = listOf("c")), nowMs = 2L)
        assertEquals(2, cache.size())
        assertEquals(
            AdaptiveCacheDecision.ATTEMPT,
            cache.decisionFor(cacheKey(ids = listOf("a")), nowMs = 3L)
        )
        assertEquals(
            AdaptiveCacheDecision.USE_CACHED_SUCCESS,
            cache.decisionFor(cacheKey(ids = listOf("c")), nowMs = 3L)
        )
    }

    @Test
    fun diagnosticsJsonEscapesStringsAndReportsPlan() {
        val discovery = AdaptiveDiscovery(
            apiLevel = 34,
            buildFingerprint = "fp\"with\\escapes\nand\u0001control",
            listedCameraIds = listOf("0", "1"),
            candidates = logicalCandidates(),
            concurrentSets = listOf(setOf("0", "1")),
            notes = listOf("note with \"quotes\" and \ttab")
        )
        val plan = AdaptiveMultiCamera.plan(
            discovery.candidates, discovery.concurrentSets, "0", displayZoom = 3f
        )
        val json = discovery.diagnostics(plan, generatedAtMs = 42L).toJson()

        assertTrue(json.startsWith("{"))
        assertTrue(json.endsWith("}"))
        assertTrue(json.contains("\"apiLevel\":34"))
        assertTrue(json.contains("fp\\\"with\\\\escapes\\nand\\u0001control"))
        assertTrue(json.contains("note with \\\"quotes\\\" and \\ttab"))
        assertFalse(json.contains("\"strategy\":\"LOGICAL_PHYSICAL\""))
        assertTrue(json.contains("\"kind\":\"FRONT_REAR\""))
        assertTrue(json.contains("\"desiredLensId\":\"4\""))
        assertTrue(json.contains("\"physicalChild\":true"))
        assertTrue(json.contains("\"1920x1080\""))
        // No raw control characters survive into the export.
        assertFalse(json.any { it < ' ' })
    }

    @Test
    fun jsonEscapeHandlesEverySpecialCharacter() {
        assertEquals(
            "\\\"\\\\\\n\\r\\t\\b\\f\\u0000\\u001f",
            AdaptiveMultiCamera.jsonEscape("\"\\\n\r\t\b\u000C\u0000\u001F")
        )
        assertEquals("plain", AdaptiveMultiCamera.jsonEscape("plain"))
    }

    @Test
    fun planWithoutOriginalCameraHasNoFallbackButKeepsNotes() {
        val plan = AdaptiveMultiCamera.plan(
            candidates = logicalCandidates(),
            concurrentSets = emptyList(),
            originalCameraId = null
        )
        assertTrue(plan.attempts.none { it.strategy == AdaptiveStrategy.ORIGINAL_FALLBACK })
        assertTrue(plan.notes.any { it.contains("no original camera") })
        assertTrue(plan.notes.any { it.contains("no declared concurrent") })
    }
    @Test
    fun undeclaredConcurrentOnlyAsIsolatedExperiment() {
        val candidates = listOf(
            lens("0", 1f, listed = true),
            lens("2", 3f, listed = true),
            lens("1", 1f, listed = true, facing = AdaptiveFacing.FRONT)
        )
        // Default: no undeclared attempts.
        val declaredOnly = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("0", "1")),
            originalCameraId = "0"
        )
        assertTrue(
            declaredOnly.attempts.none {
                it.strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT
            }
        )
        // Opt-in experiment: adjacent rear pair, marked undeclared.
        val experiment = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("0", "1")),
            originalCameraId = "0",
            allowUndeclaredConcurrentExperiment = true
        )
        val undeclared = experiment.attempts.filter {
            "undeclared" in it.notes
        }
        assertEquals(1, undeclared.size)
        assertEquals(listOf("0", "2"), undeclared.first().lensIds)
        // A declared rear+rear set suppresses the experiment.
        val declared = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("0", "2")),
            originalCameraId = "0",
            allowUndeclaredConcurrentExperiment = true
        )
        assertTrue(declared.attempts.none { "undeclared" in it.notes })
        assertTrue(
            declared.attempts.any {
                it.strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT
            }
        )
    }

    @Test
    fun switchGenerationAdvancesOnlyOnLensChange() {
        // Repeated same destination inside the coalesce window keeps
        // the generation, so the scheduled job binds exactly once.
        var generation = 7L
        repeat(5) {
            generation = AdaptiveMultiCamera.nextSwitchGeneration(
                generation, pendingLensId = "tele", requestedLensId = "tele"
            )
        }
        assertEquals(7L, generation)
        // A different lens advances it; no pending lens also advances.
        assertEquals(
            8L,
            AdaptiveMultiCamera.nextSwitchGeneration(7L, "tele", "wide")
        )
        assertEquals(
            8L,
            AdaptiveMultiCamera.nextSwitchGeneration(7L, null, "tele")
        )
    }

    @Test
    fun hiddenLogicalAndHiddenPairsOnlyAsExperiments() {
        val candidates = listOf(
            AdaptiveLensCandidate(
                id = "9", listed = false, openable = false,
                facing = AdaptiveFacing.BACK,
                isLogicalMultiCamera = true,
                physicalCameraIds = listOf("2", "3")
            ),
            lens("2", 0.6f, physicalChild = true, parent = "9"),
            lens("3", 1f, physicalChild = true, parent = "9"),
            lens("0", 1f, listed = true)
        )
        val off = AdaptiveMultiCamera.plan(
            candidates = candidates, originalCameraId = "0"
        )
        assertTrue(off.attempts.none { "hidden" in it.notes })
        val on = AdaptiveMultiCamera.plan(
            candidates = candidates, originalCameraId = "0",
            allowUndeclaredConcurrentExperiment = true
        )
        val hiddenLogical = on.attempts.filter {
            "hidden" in it.notes &&
                it.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL
        }
        assertTrue(hiddenLogical.isEmpty())
        val hiddenPairs = on.attempts.filter {
            "hidden" in it.notes &&
                it.strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT
        }
        assertTrue(hiddenPairs.isNotEmpty())
        assertTrue(hiddenPairs.all { it.lensIds.size == 2 })
    }

    @Test
    fun runtimeRetryGateSuspendsAfterSecondFailureDespiteSuccessfulBind() {
        val gate = AdaptiveRuntimeRetryGate(stableResetMs = 300_000L)
        // First runtime failure: one retry is allowed.
        assertEquals(
            AdaptiveRuntimeRetryGate.Decision.RETRY_ONCE,
            gate.onRuntimeFailure(nowMs = 1_000L, recording = false)
        )
        // The retry bind succeeds. That must NOT clear the count.
        gate.onBindSuccess(nowMs = 2_000L)
        assertEquals(1, gate.failureCount)
        // Second failure shortly after, successful bind in between:
        // suspend for the session instead of looping forever.
        assertEquals(
            AdaptiveRuntimeRetryGate.Decision.SUSPEND_SESSION,
            gate.onRuntimeFailure(nowMs = 3_000L, recording = false)
        )
        assertEquals(2, gate.failureCount)
        // Explicit user Retry is the immediate reset.
        gate.resetExplicit()
        assertEquals(0, gate.failureCount)
        assertEquals(
            AdaptiveRuntimeRetryGate.Decision.RETRY_ONCE,
            gate.onRuntimeFailure(nowMs = 4_000L, recording = false)
        )
    }

    @Test
    fun runtimeRetryGateResetsOnlyAfterLongStableRun() {
        val gate = AdaptiveRuntimeRetryGate(stableResetMs = 300_000L)
        gate.onRuntimeFailure(nowMs = 0L, recording = false)
        gate.onBindSuccess(nowMs = 1_000L)
        // Stable ticks before the threshold keep the count.
        assertFalse(gate.onStableTick(nowMs = 1_000L + 299_999L))
        assertEquals(1, gate.failureCount)
        // A genuinely long stable run clears it.
        assertTrue(gate.onStableTick(nowMs = 1_000L + 300_000L))
        assertEquals(0, gate.failureCount)
        // Recording failures never retry in place.
        assertEquals(
            AdaptiveRuntimeRetryGate.Decision.SUSPEND_SESSION,
            gate.onRuntimeFailure(nowMs = 400_000L, recording = true)
        )
    }

    @Test
    fun longAnimationSameLensRequestsProduceOneBind() {
        // Real switch flow: coalesce window fires, bind starts, then
        // the long spring animation keeps publishing the same
        // destination for many frames. Exactly one bind may run.
        val gate = AdaptiveSwitchBindGate()
        var bindCount = 0
        fun request(lensId: String) {
            when (gate.request(lensId)) {
                AdaptiveSwitchBindGate.RequestDecision.SCHEDULE -> {
                    if (gate.beginBind(lensId)) bindCount++
                }
                AdaptiveSwitchBindGate.RequestDecision.IGNORE_ALREADY_BINDING,
                AdaptiveSwitchBindGate.RequestDecision.PENDING_LATEST -> Unit
            }
        }
        request("tele")
        repeat(60) { request("tele") } // spring frames during the bind
        assertEquals(1, bindCount)
        // Bind finishes; no pending same-lens request is rebound.
        assertNull(gate.finishBind("tele"))
        assertEquals(1, bindCount)
    }

    @Test
    fun differentLensDuringBindChainsLatestOnce() {
        val gate = AdaptiveSwitchBindGate()
        assertEquals(
            AdaptiveSwitchBindGate.RequestDecision.SCHEDULE,
            gate.request("tele")
        )
        // Reservation is synchronous: a second schedule attempt for
        // the same lens before the coroutine runs is ignored, and a
        // different lens is pending, never a second concurrent swap.
        assertEquals(
            AdaptiveSwitchBindGate.RequestDecision.IGNORE_ALREADY_BINDING,
            gate.request("tele")
        )
        assertTrue(gate.beginBind("tele"))
        assertEquals(
            AdaptiveSwitchBindGate.RequestDecision.PENDING_LATEST,
            gate.request("wide")
        )
        // Latest destination wins over an earlier pending one.
        assertEquals(
            AdaptiveSwitchBindGate.RequestDecision.PENDING_LATEST,
            gate.request("ultra")
        )
        assertEquals("ultra", gate.finishBind("tele"))
        // Returning inside the active group cancels the pending chain.
        assertTrue(gate.beginBind("ultra"))
        gate.request("wide")
        gate.cancelPending()
        assertNull(gate.finishBind("ultra"))
    }


    @Test
    fun rapidDestinationInsideCoalesceWindowIsNotDropped() {
        // Tap A, then B inside A's coalesce window: A is scheduled,
        // B is latest pending, and the coalesce job reads B as the
        // target. Promoting B must succeed or B never enters.
        val gate = AdaptiveSwitchBindGate()
        assertEquals(
            AdaptiveSwitchBindGate.RequestDecision.SCHEDULE,
            gate.request("tele")
        )
        assertEquals(
            AdaptiveSwitchBindGate.RequestDecision.PENDING_LATEST,
            gate.request("ultra")
        )
        assertTrue(gate.beginBind("ultra"))
        assertEquals("ultra", gate.bindingLensId)
        assertNull(gate.finishBind("ultra"))
    }

    @Test
    fun queuedIntermediateSwapNeverExecutesAfterLatest() {
        val coordinator = AdaptiveSwapCoordinator()
        val first = coordinator.request("3", 3f, swapInFlight = false)
        assertTrue(coordinator.shouldExecute(first))
        // While first runs, intermediate then latest queue up.
        val intermediate =
            coordinator.request("2", 0.5f, swapInFlight = true)
        val latest = coordinator.request("0", 1f, swapInFlight = true)
        coordinator.markHandled(first)
        val chained = coordinator.consumePendingAfter(first)
        assertEquals(latest, chained)
        coordinator.markHandled(latest)
        // Queued intermediate caller acquires the mutex afterwards:
        // superseded, its sensor is never opened.
        assertFalse(coordinator.shouldExecute(intermediate))
        assertFalse(coordinator.shouldExecute(latest))
    }

    @Test
    fun teardownInvalidatesQueuedSwapTickets() {
        val coordinator = AdaptiveSwapCoordinator()
        val queued = coordinator.request("2", 0.5f, swapInFlight = true)
        coordinator.invalidate()
        assertFalse(coordinator.isCurrent(queued))
        assertFalse(coordinator.shouldExecute(queued))
        // A request after teardown belongs to the new generation.
        val fresh = coordinator.request("0", 1f, swapInFlight = false)
        assertTrue(coordinator.shouldExecute(fresh))
    }

    @Test
    fun failedSwapBacksOffSameDestinationOnly() {
        // Field log 1.12.9: partner open failed with Camera2 error 2
        // and the spring zoom retried it 48 times in about 25 s.
        val gate = AdaptiveSwapRetryGate(backoffMs = 2_000L)
        assertTrue(gate.shouldAttempt("2", nowMs = 0L))
        assertEquals(2_000L, gate.recordFailure("2", nowMs = 0L) ?: -1L)
        assertFalse(gate.shouldAttempt("2", nowMs = 180L))
        assertFalse(gate.shouldAttempt("2", nowMs = 1_999L))
        // Suppression is logged once, not on every spring frame.
        assertTrue(gate.shouldLogSuppression("2", nowMs = 180L))
        assertFalse(gate.shouldLogSuppression("2", nowMs = 360L))
        // A different destination is never blocked by the failure.
        assertTrue(gate.shouldAttempt("3", nowMs = 180L))
        // After the backoff the same destination may retry, and a
        // success clears the failure completely.
        assertTrue(gate.shouldAttempt("2", nowMs = 2_000L))
        // Consecutive failures double the scheduled retry delay.
        assertEquals(4_000L, gate.recordFailure("2", nowMs = 2_000L) ?: -1L)
        assertFalse(gate.shouldAttempt("2", nowMs = 5_999L))
        assertTrue(gate.shouldAttempt("2", nowMs = 6_000L))
        gate.recordSuccess()
        assertTrue(gate.shouldAttempt("2", nowMs = 6_100L))
    }

    @Test
    fun failedSwapAutomaticRetryIsBounded() {
        val gate = AdaptiveSwapRetryGate(backoffMs = 2_000L)
        assertEquals(2_000L, gate.recordFailure("3", nowMs = 0L) ?: -1L)
        assertEquals(4_000L, gate.recordFailure("3", nowMs = 2_000L) ?: -1L)
        assertEquals(8_000L, gate.recordFailure("3", nowMs = 6_000L) ?: -1L)
        assertEquals(16_000L, gate.recordFailure("3", nowMs = 14_000L) ?: -1L)
        // Budget exhausted: no further automatic retry is scheduled,
        // but a manual attempt after the delay is still allowed.
        assertNull(gate.recordFailure("3", nowMs = 30_000L))
        assertFalse(gate.shouldAttempt("3", nowMs = 31_000L))
        assertTrue(gate.shouldAttempt("3", nowMs = 62_000L))
        // A different destination resets the consecutive count.
        assertEquals(2_000L, gate.recordFailure("2", nowMs = 62_000L) ?: -1L)
    }

    @Test
    fun onlyTrueSwapFailureRecordsBackoff() {
        assertTrue(AdaptiveSwapFailureKind.TRUE_FAILURE.recordsBackoff)
        assertFalse(AdaptiveSwapFailureKind.CANCELLATION.recordsBackoff)
        assertFalse(AdaptiveSwapFailureKind.TEARDOWN.recordsBackoff)
    }

    @Test
    fun recoveryDedupeHandlesOnceThenEscalates() {
        val dedupe = AdaptiveRecoveryDedupe()
        assertEquals(
            AdaptiveRecoveryDedupe.Decision.HANDLE,
            dedupe.begin("group=[0] bad=[0]")
        )
        // Same tick while handling: suppressed, no cache rewrite loop.
        assertEquals(
            AdaptiveRecoveryDedupe.Decision.SUPPRESS,
            dedupe.begin("group=[0] bad=[0]")
        )
        dedupe.finish()
        // Identical signature after recovery: escalate, not retry.
        assertEquals(
            AdaptiveRecoveryDedupe.Decision.ESCALATE,
            dedupe.begin("group=[0] bad=[0]")
        )
        dedupe.finish()
        // Healthy tick resets; a later failure handles again.
        dedupe.clearIfHealthy(emptySet())
        assertEquals(
            AdaptiveRecoveryDedupe.Decision.HANDLE,
            dedupe.begin("group=[0] bad=[0]")
        )
    }

    @Test
    fun performanceAcceptanceRejectsEdgeGroupThroughput() {
        // Measured Edge Photo group: 30 requested, 7-8 delivered.
        val verdict = AdaptivePerformancePolicy.evaluate(
            AdaptivePerformanceSample(
                requestedFps = 30,
                displayedSourceFps = 8.0f,
                drawnFps = 7.5f,
                frameAgeMs = 120L,
                frameAgeStartMs = 40L,
                windowMs = 700L
            )
        )
        assertFalse(verdict.accepted)
        assertTrue(verdict.reason.contains("performance below target"))
        assertEquals(27f, verdict.requiredFps, 0.01f)
    }

    @Test
    fun performanceAcceptanceRequiresNinetyPercentAndStableAge() {
        assertTrue(
            AdaptivePerformancePolicy.evaluate(
                AdaptivePerformanceSample(30, 29.5f, 29.0f, 40L, 38L, 700L)
            ).accepted
        )
        // Source fine but drawn output lagging is still a reject.
        assertFalse(
            AdaptivePerformancePolicy.evaluate(
                AdaptivePerformanceSample(30, 30f, 20f, 40L, 38L, 700L)
            ).accepted
        )
        // Growing displayed-frame age means accumulating delay.
        assertFalse(
            AdaptivePerformancePolicy.evaluate(
                AdaptivePerformanceSample(30, 29f, 29f, 140L, 30L, 700L)
            ).accepted
        )
        // 60 fps groups use the same fraction.
        assertTrue(
            AdaptivePerformancePolicy.evaluate(
                AdaptivePerformanceSample(60, 55f, 54.5f, 30L, 28L, 700L)
            ).accepted
        )
        assertFalse(
            AdaptivePerformancePolicy.evaluate(
                AdaptivePerformanceSample(60, 50f, 55f, 30L, 28L, 700L)
            ).accepted
        )
        // Performance failure is remembered for this build+app
        // version (explicit Retry / update clears it), so a group
        // that cannot sustain fps is not re-explored every opening.
        assertEquals(
            AdaptiveFailureClass.DETERMINISTIC,
            AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET.failureClass
        )
    }

    @Test
    fun stableGroupAcceptanceRequiresEverySensorAtRate() {
        val sample = AdaptivePerformanceSample(
            30, 29.5f, 29.0f, 40L, 38L, 700L
        )
        assertTrue(
            AdaptivePerformancePolicy.evaluateStableGroup(
                sample, mapOf("2" to 29f, "0" to 28f)
            ).accepted
        )
        // Field signature: visible sensor fine alone, both sensors
        // halve when streaming together. Never accept that group.
        val verdict = AdaptivePerformancePolicy.evaluateStableGroup(
            sample, mapOf("2" to 12f, "0" to 12f)
        )
        assertFalse(verdict.accepted)
        assertTrue(verdict.reason.contains("stable group"))
        assertFalse(
            AdaptivePerformancePolicy.evaluateStableGroup(
                sample, mapOf("2" to 29f, "0" to 0f)
            ).accepted
        )
    }

    @Test
    fun logicalPhysicalDisabledConcurrentPrivateOnly() {
        // Android guarantees physical-stream replacement only for
        // YUV/RAW. PRIVATE physical buffers are implementation-defined
        // and produced chroma-zero green in the field; they must never
        // be offered for a logical-physical group again.
        assertTrue(
            AdaptiveTransportPolicy.outputTypes(
                AdaptiveStrategy.LOGICAL_PHYSICAL
            ).isEmpty()
        )
        assertEquals(
            listOf(AdaptiveOutputType.PRIVATE),
            AdaptiveTransportPolicy.outputTypes(
                AdaptiveStrategy.CONCURRENT_INDEPENDENT
            )
        )
        assertTrue(
            AdaptiveTransportPolicy.outputTypes(
                AdaptiveStrategy.ORIGINAL_FALLBACK
            ).isEmpty()
        )
    }

    @Test
    fun colourProofNeedsRepeatedRecentAdvancingSamples() {
        fun sample(
            atMs: Long, frame: Long, ageMs: Long = 20L,
            r: Float = 0.30f, g: Float = 0.32f, b: Float = 0.28f
        ) = AdaptiveColourSample(atMs, frame, ageMs, r, g, b)
        // One early dark sample passed in 1.12.6, then green appeared.
        assertEquals(
            AdaptiveColourVerdict.INCOMPLETE,
            AdaptiveColourProofPolicy.evaluate(
                listOf(sample(0L, 1L, r = 0.01f, g = 0.02f, b = 0.01f))
            )
        )
        // Same latched frame sampled repeatedly is not settling proof.
        assertEquals(
            AdaptiveColourVerdict.INCOMPLETE,
            AdaptiveColourProofPolicy.evaluate(
                listOf(sample(0L, 7L), sample(150L, 7L), sample(300L, 7L))
            )
        )
        // Stale frames do not count.
        assertEquals(
            AdaptiveColourVerdict.INCOMPLETE,
            AdaptiveColourProofPolicy.evaluate(
                listOf(
                    sample(0L, 1L), sample(150L, 5L),
                    sample(300L, 9L, ageMs = 900L)
                )
            )
        )
        // Repeated advancing recent neutral samples pass, dark too.
        assertEquals(
            AdaptiveColourVerdict.PASS,
            AdaptiveColourProofPolicy.evaluate(
                listOf(sample(0L, 1L), sample(150L, 5L), sample(300L, 9L))
            )
        )
        assertEquals(
            AdaptiveColourVerdict.PASS,
            AdaptiveColourProofPolicy.evaluate(
                listOf(
                    sample(0L, 1L, r = 0.02f, g = 0.021f, b = 0.019f),
                    sample(150L, 5L, r = 0.02f, g = 0.021f, b = 0.019f),
                    sample(300L, 9L, r = 0.02f, g = 0.021f, b = 0.019f)
                )
            )
        )
        // Green appearing on a later sample rejects the whole proof,
        // including a dark chroma-zero signature.
        assertEquals(
            AdaptiveColourVerdict.GREEN,
            AdaptiveColourProofPolicy.evaluate(
                listOf(
                    sample(0L, 1L), sample(150L, 5L),
                    sample(300L, 9L, r = 0.01f, g = 0.20f, b = 0.01f)
                )
            )
        )
        assertTrue(
            AdaptiveColourProofPolicy.isChromaZeroGreen(0.005f, 0.05f, 0.004f)
        )
        assertFalse(
            AdaptiveColourProofPolicy.isChromaZeroGreen(0.10f, 0.16f, 0.08f)
        )
    }

    @Test
    fun undeclaredConcurrentPairsOnlyNoTripleNoLogical() {
        // Edge shape: logical 4 with physical 2/0/3, concurrent sets
        // only front+rear. Adjacent pairs work in the field while
        // invoking a third sensor blacks/stalls, so candidate rank
        // puts pairs before the triple; logical-physical YUV
        // (cached green) is only a later fallback.
        val candidates = listOf(
            logicalParent("4", listOf("2", "0", "3")),
            lens("2", 0.5f, listed = true, physicalChild = true, parent = "4"),
            lens("0", 1f, listed = true, physicalChild = true, parent = "4"),
            lens("3", 3f, listed = true, physicalChild = true, parent = "4"),
            lens("1", 1f, listed = true, facing = AdaptiveFacing.FRONT)
        )
        val plan = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = listOf(setOf("0", "1")),
            originalCameraId = "4",
            displayZoom = 1f,
            allowUndeclaredConcurrentExperiment = true
        )
        val tripleIndex = plan.attempts.indexOfFirst {
            it.strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT &&
                it.lensIds == listOf("2", "0", "3") &&
                "undeclared" in it.notes
        }
        val pairIndex = plan.attempts.indexOfFirst {
            it.strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT &&
                it.lensIds == listOf("0", "3") && "undeclared" in it.notes
        }
        val logicalIndex = plan.attempts.indexOfFirst {
            it.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL
        }
        assertTrue(tripleIndex < 0)
        assertTrue(pairIndex >= 0)
        assertTrue(logicalIndex < 0)
        assertTrue(
            AdaptivePerformancePolicy.groupRank(
                listOf(1f, 3f), 1f, 1f
            ) < AdaptivePerformancePolicy.groupRank(
                listOf(0.5f, 1f, 3f), 1f, 1f
            )
        )
    }

    @Test
    fun pairsRankBeforeTripleAndFollowZoomDirection() {
        val pairUp = AdaptivePerformancePolicy.groupRank(
            listOf(1f, 3f), desiredFactor = 1f, displayZoom = 1f
        )
        val pairDown = AdaptivePerformancePolicy.groupRank(
            listOf(0.5f, 1f), desiredFactor = 1f, displayZoom = 1f
        )
        val triple = AdaptivePerformancePolicy.groupRank(
            listOf(0.5f, 1f, 3f), desiredFactor = 1f, displayZoom = 1f
        )
        assertTrue(pairUp < triple)
        assertTrue(pairUp < pairDown)
        assertTrue(
            AdaptivePerformancePolicy.groupRank(
                listOf(0.5f, 1f), 1f, 0.8f
            ) < AdaptivePerformancePolicy.groupRank(
                listOf(1f, 3f), 1f, 0.8f
            )
        )
    }

    @Test
    fun photoPreviewOrderPrefersSmallestAdequateSize() {
        val ordered = AdaptivePerformancePolicy.photoPreviewSizeOrder(
            commonSizes = listOf(
                AdaptiveStreamSize(1920, 1088),
                AdaptiveStreamSize(1280, 720),
                AdaptiveStreamSize(640, 360),
                AdaptiveStreamSize(1600, 904),
                AdaptiveStreamSize(1280, 960) // wrong aspect
            ),
            exact = AdaptiveStreamSize(1920, 1088)
        )
        assertEquals(AdaptiveStreamSize(1280, 720), ordered.first())
        assertFalse(ordered.contains(AdaptiveStreamSize(1280, 960)))
        assertTrue(
            ordered.indexOf(AdaptiveStreamSize(1920, 1088)) >
                ordered.indexOf(AdaptiveStreamSize(1280, 720))
        )
    }

    @Test
    fun yuvLayoutDirectForSemiPlanarPaddedPlanes() {
        val layout = AdaptiveYuvLayoutPolicy.decide(
            width = 1920, height = 1088,
            yRowStride = 2048, yPixelStride = 1,
            uRowStride = 2048, uPixelStride = 2,
            vRowStride = 2048, vPixelStride = 2
        )
        assertTrue(layout.direct)
        assertEquals(2048, layout.yTextureWidth)
        assertEquals(1024, layout.uvTextureWidth)
        assertEquals(1919f / 2048f, layout.yScaleX, 0.0001f)
        assertEquals(959f / 1024f, layout.uvScaleX, 0.0001f)
        // Planar chroma cannot upload as one LA texture: repack.
        val planar = AdaptiveYuvLayoutPolicy.decide(
            width = 1920, height = 1088,
            yRowStride = 1920, yPixelStride = 1,
            uRowStride = 960, uPixelStride = 1,
            vRowStride = 960, vPixelStride = 1
        )
        assertFalse(planar.direct)
    }

    @Test
    fun engineStatusDescribeKeepsFieldsAfterKnownCpu() {
        // Regression: "cpu=" + if (...) ... else "unknown" + rest put
        // the whole tail in the else branch, so a known CPU value
        // silently dropped thermal/switch from describe().
        val text = Camera2VideoEngine.AdaptiveEngineStatus(
            active = true,
            strategy = AdaptiveStrategy.LOGICAL_PHYSICAL,
            activeLensIds = listOf("2", "0", "3"),
            displayedLensId = "3",
            width = 1280,
            height = 720,
            savedStillWidth = 4000,
            savedStillHeight = 3000,
            savedVideoWidth = 1080,
            savedVideoHeight = 1920,
            fps = 30,
            outputType = AdaptiveOutputType.YUV_420_888,
            sourceFps = mapOf("3" to 29.5f),
            switchLatencyMs = 42L,
            drawnFps = 29.0f,
            processCpuPercent = 137f,
            thermalStatus = "light"
        ).describe()
        assertTrue(text.contains("pair stream 1280x720@30"))
        assertTrue(text.contains("saved JPEG 4000x3000"))
        assertTrue(text.contains("saved video 1080x1920"))
        assertTrue(text.contains("cpu=137%"))
        assertTrue(text.contains("thermal=light"))
        assertTrue(text.contains("last switch 42 ms"))
        // Unknown CPU keeps the tail too.
        val unknown = Camera2VideoEngine.AdaptiveEngineStatus(
            active = true,
            activeLensIds = listOf("0"),
            displayedLensId = "0",
            processCpuPercent = -1f,
            thermalStatus = "none"
        ).describe()
        assertTrue(unknown.contains("cpu=unknown"))
        assertTrue(unknown.contains("thermal=none"))
    }

    @Test
    fun openingDeadlineCapsExperimentBeforeOriginalRoute() {
        assertEquals(3_500L, AdaptiveOpeningPolicy.budgetMs(false))
        assertEquals(4_000L, AdaptiveOpeningPolicy.budgetMs(true))
        // A fresh attempt needs room for frame/colour proof
        // (performance acceptance is background, 2 s, and does not
        // block opening); near the deadline no new group is started.
        assertTrue(AdaptiveOpeningPolicy.canStartAttempt(3_500L))
        assertTrue(AdaptiveOpeningPolicy.canStartAttempt(900L))
        assertFalse(AdaptiveOpeningPolicy.canStartAttempt(899L))
        assertFalse(AdaptiveOpeningPolicy.canStartAttempt(0L))
        // Stage timeouts respect cap and reserve for later stages.
        assertEquals(
            2_500L,
            AdaptiveOpeningPolicy.stageTimeoutMs(3_500L, 2_500L, 850L)
        )
        assertEquals(
            1_350L,
            AdaptiveOpeningPolicy.stageTimeoutMs(2_200L, 2_500L, 850L)
        )
        assertEquals(
            0L,
            AdaptiveOpeningPolicy.stageTimeoutMs(800L, 2_500L, 850L)
        )
    }

    @Test
    fun diagnosticsJsonKeepsLastActiveEngineAndPerformance() {
        val json = AdaptiveMultiCamera.diagnosticsToJson(
            AdaptiveDiagnostics(
                apiLevel = 37,
                buildFingerprint = "test",
                engineStatus = "logical multi-camera; active sensors 2, 0, 3",
                currentEngineStatus = "original method; fallback: paused",
                performance = listOf("displayedFps=29.5 drawnFps=29.0")
            )
        )
        assertTrue(json.contains("\"engineStatus\":\"logical multi-camera"))
        assertTrue(json.contains("\"currentEngineStatus\":\"original method"))
        assertTrue(json.contains("\"performance\":[\"displayedFps=29.5"))
    }

    @Test
    fun visibleTargetPrewarmsWithinTenPercentAndSwitchesAtThreshold() {
        val thresholds = listOf(0.6f, 1f, 3f)
        // Far from the 3x threshold: visible sensor only.
        var decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 2.5f, previousZoom = 2.4f,
            visibleIndex = 1, currentTargetIndices = setOf(1)
        )
        assertEquals(setOf(1), decision.targetIndices)
        assertNull(decision.prewarmIndex)
        // Within ~10% and moving up: prewarm tele, still show main.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 2.75f, previousZoom = 2.6f,
            visibleIndex = 1, currentTargetIndices = setOf(1)
        )
        assertEquals(setOf(1, 2), decision.targetIndices)
        assertEquals(2, decision.prewarmIndex)
        assertEquals(1, decision.requestIndex)
        // Crossing the optical threshold requests tele; main stays
        // targeted (and cropped) until tele delivers a fresh frame.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 3.0f, previousZoom = 2.9f,
            visibleIndex = 1, currentTargetIndices = setOf(1, 2)
        )
        assertEquals(2, decision.desiredIndex)
        assertEquals(setOf(1, 2), decision.targetIndices)
        assertEquals(2, decision.requestIndex)
        // Downward approach prewarms main before the switch-down point.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 3.1f, previousZoom = 3.3f,
            visibleIndex = 2, currentTargetIndices = setOf(2)
        )
        assertEquals(setOf(2, 1), decision.targetIndices)
        assertEquals(2, decision.requestIndex)
        // Below the hysteresis switch-down point main is requested.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 2.9f, previousZoom = 3.0f,
            visibleIndex = 2, currentTargetIndices = setOf(2, 1)
        )
        assertEquals(1, decision.desiredIndex)
        assertEquals(1, decision.requestIndex)
    }

    @Test
    fun visibleTargetHysteresisInversionAndOldTargetRemoval() {
        val thresholds = listOf(0.6f, 1f, 3f)
        // Reversal inside the hysteresis band keeps the prewarm...
        var decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 2.8f, previousZoom = 2.9f,
            visibleIndex = 1, currentTargetIndices = setOf(1, 2)
        )
        assertEquals(setOf(1, 2), decision.targetIndices)
        // ...moving decisively away removes it.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 2.5f, previousZoom = 2.8f,
            visibleIndex = 1, currentTargetIndices = setOf(1, 2)
        )
        assertEquals(setOf(1), decision.targetIndices)
        // Just after switching to tele the old main target is retained
        // through the dwell, then removed: back to one sensor.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 3.0f, previousZoom = 3.0f,
            visibleIndex = 2, currentTargetIndices = setOf(1, 2),
            displayedSwitchAtMs = 1_000L, nowMs = 1_100L
        )
        assertEquals(setOf(2, 1), decision.targetIndices)
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 3.0f, previousZoom = 3.0f,
            visibleIndex = 2, currentTargetIndices = setOf(1, 2),
            displayedSwitchAtMs = 1_000L, nowMs = 1_900L
        )
        assertEquals(setOf(2), decision.targetIndices)
        // Moving beyond the hysteresis band removes old immediately.
        decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 3.2f, previousZoom = 3.0f,
            visibleIndex = 2, currentTargetIndices = setOf(1, 2),
            displayedSwitchAtMs = 1_000L, nowMs = 1_050L
        )
        assertEquals(setOf(2), decision.targetIndices)
    }

    @Test
    fun visibleTargetNeverExceedsTwoAndFastZoomSkipsIntermediate() {
        val thresholds = listOf(0.6f, 1f, 3f, 10f)
        // 0.6 -> 10 in one gesture: destination targeted directly,
        // intermediate sensors never targeted, at most two active.
        val decision = AdaptiveVisibleTargetPolicy.decide(
            thresholds, displayZoom = 10f, previousZoom = 0.6f,
            visibleIndex = 0, currentTargetIndices = setOf(0)
        )
        assertEquals(3, decision.desiredIndex)
        assertEquals(setOf(0, 3), decision.targetIndices)
        assertTrue(decision.targetIndices.size <= 2)
        // Every zoom/direction combination respects the limit.
        for (visible in thresholds.indices) {
            for (zoom in listOf(0.5f, 0.9f, 1f, 2.8f, 3f, 9.5f, 10f, 20f)) {
                for (previous in listOf(0.5f, 3f, 20f)) {
                    val d = AdaptiveVisibleTargetPolicy.decide(
                        thresholds, zoom, previous, visible,
                        setOf(visible)
                    )
                    assertTrue(d.targetIndices.size <= 2)
                    assertTrue(visible in d.targetIndices)
                }
            }
        }
    }

    @Test
    fun singleVariantIsStable720pInEveryMode() {
        val common = listOf(
            AdaptiveStreamSize(1920, 1088),
            AdaptiveStreamSize(1280, 720),
            AdaptiveStreamSize(640, 360)
        )
        assertEquals(
            AdaptiveStreamSize(1280, 720),
            AdaptivePerformancePolicy.singleVariantSize(
                enableStillCapture = true,
                exact = AdaptiveStreamSize(1920, 1088),
                commonSizes = common
            )
        )
        // No 720p common size: no fallback resolution is tried.
        assertNull(
            AdaptivePerformancePolicy.singleVariantSize(
                enableStillCapture = true,
                exact = AdaptiveStreamSize(1920, 1088),
                commonSizes = listOf(AdaptiveStreamSize(1920, 1088))
            )
        )
        // Video/Live use the same stable 720p pair stream as Photo:
        // requiring both sensors at the exact negotiated 1080p/4K
        // size let ultra-wide+main open but main+tele fail, so
        // zooming to tele stayed a main-sensor crop.
        assertEquals(
            AdaptiveStreamSize(1280, 720),
            AdaptivePerformancePolicy.singleVariantSize(
                enableStillCapture = false,
                exact = AdaptiveStreamSize(1920, 1088),
                commonSizes = common
            )
        )
        assertEquals(
            AdaptiveStreamSize(1280, 720),
            AdaptivePerformancePolicy.singleVariantSize(
                enableStillCapture = false,
                exact = AdaptiveStreamSize(3840, 2160),
                commonSizes = common
            )
        )
        // No common 720p: no exact-size retry either.
        assertNull(
            AdaptivePerformancePolicy.singleVariantSize(
                enableStillCapture = false,
                exact = AdaptiveStreamSize(1920, 1088),
                commonSizes = listOf(AdaptiveStreamSize(1920, 1088))
            )
        )
        // A negotiated size smaller than 720p is kept as-is.
        assertEquals(
            AdaptiveStreamSize(640, 360),
            AdaptivePerformancePolicy.singleVariantSize(
                enableStillCapture = false,
                exact = AdaptiveStreamSize(640, 360),
                commonSizes = common
            )
        )
    }

    @Test
    fun highResolutionPreviewFallsBackTo720ForSamePairMode() {
        val common = listOf(
            AdaptiveStreamSize(1920, 1080),
            AdaptiveStreamSize(1280, 720),
            AdaptiveStreamSize(640, 360)
        )
        // Photo and Video try 1080p first, then stable 720p.
        for ((mode, still) in listOf("PHOTO" to true, "VIDEO" to false)) {
            assertEquals(
                listOf(
                    AdaptiveStreamSize(1920, 1080),
                    AdaptiveStreamSize(1280, 720)
                ),
                AdaptivePerformancePolicy.previewVariantSizes(
                    highResolutionPreview = true,
                    modeName = mode,
                    enableStillCapture = still,
                    exact = AdaptiveStreamSize(3840, 2160),
                    commonSizes = common
                )
            )
        }
        // Live and option-off keep exactly the stable 720p stream.
        for ((enabled, mode, still) in listOf(
            Triple(true, "LIVE", false),
            Triple(false, "PHOTO", true),
            Triple(false, "VIDEO", false)
        )) {
            assertEquals(
                listOf(AdaptiveStreamSize(1280, 720)),
                AdaptivePerformancePolicy.previewVariantSizes(
                    highResolutionPreview = enabled,
                    modeName = mode,
                    enableStillCapture = still,
                    exact = AdaptiveStreamSize(1920, 1080),
                    commonSizes = common
                )
            )
        }
        // No common exact 1920x1080 (1088 is a different stream size):
        // stable 720p only, no invented substitute.
        assertEquals(
            listOf(AdaptiveStreamSize(1280, 720)),
            AdaptivePerformancePolicy.previewVariantSizes(
                highResolutionPreview = true,
                modeName = "VIDEO",
                enableStillCapture = false,
                exact = AdaptiveStreamSize(1920, 1080),
                commonSizes = listOf(
                    AdaptiveStreamSize(1920, 1088),
                    AdaptiveStreamSize(1280, 720)
                )
            )
        )
        assertTrue(
            AdaptivePerformancePolicy.isHighResolutionPreviewSize(
                AdaptiveStreamSize(1920, 1080)
            )
        )
        assertFalse(
            AdaptivePerformancePolicy.isHighResolutionPreviewSize(
                AdaptiveStreamSize(1280, 720)
            )
        )
    }

    @Test
    fun forceModeSkipsDeterministicFailureButRetriesTemporary() {
        assertEquals(
            AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE,
            AdaptiveCachePolicy.effectiveDecision(
                AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE,
                forceAdaptiveMode = true
            )
        )
        assertEquals(
            AdaptiveCacheDecision.ATTEMPT,
            AdaptiveCachePolicy.effectiveDecision(
                AdaptiveCacheDecision
                    .SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY,
                forceAdaptiveMode = true
            )
        )
        assertEquals(
            AdaptiveCacheDecision
                .SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY,
            AdaptiveCachePolicy.effectiveDecision(
                AdaptiveCacheDecision
                    .SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY,
                forceAdaptiveMode = false
            )
        )
    }

    @Test
    fun unsupportedMarkerKeyIncludesFingerprintAndAppVersion() {
        val key = AdaptiveUnsupportedPolicy.key(
            fingerprint = "build/abc", appVersion = "1.12.3",
            modeName = "PHOTO", resolution = AdaptiveStreamSize(1280, 720),
            fps = 30, stillCapture = true
        )
        assertTrue(key.contains("unsupported-v4-colour-proof"))
        assertTrue(key.contains("build/abc"))
        assertTrue(key.contains("1.12.3"))
        assertFalse(
            key == AdaptiveUnsupportedPolicy.key(
                "build/abc", "1.12.4", "PHOTO",
                AdaptiveStreamSize(1280, 720), 30, true
            )
        )
        assertFalse(
            key == AdaptiveUnsupportedPolicy.key(
                "build/def", "1.12.3", "PHOTO",
                AdaptiveStreamSize(1280, 720), 30, true
            )
        )
    }

    @Test
    fun targetWatchdogBoundsDesiredSensorThatNeverDelivers() {
        // Edge 1.12.3: tele targeted at 3x, zero frames, GL crop kept
        // deepening on main forever. One reissue, then fallback.
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.NONE,
            AdaptiveTargetWatchdogPolicy.decide(300L, 0L, true, 0)
        )
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.REISSUE,
            AdaptiveTargetWatchdogPolicy.decide(700L, 0L, true, 0)
        )
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.NONE,
            AdaptiveTargetWatchdogPolicy.decide(900L, 0L, true, 1)
        )
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.FALLBACK,
            AdaptiveTargetWatchdogPolicy.decide(1_600L, 0L, true, 1)
        )
        // A recent delivered frame clears the watchdog...
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.NONE,
            AdaptiveTargetWatchdogPolicy.decide(
                5_000L, 1L, true, 1, lastFrameAgeMs = 20L
            )
        )
        // ...but a sensor that delivered then died is still caught.
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.FALLBACK,
            AdaptiveTargetWatchdogPolicy.decide(
                5_000L, 12L, true, 1, lastFrameAgeMs = 1_600L
            )
        )
    }

    @Test
    fun targetWatchdogDropsDeadPrewarmWithoutFailingGroup() {
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.REISSUE,
            AdaptiveTargetWatchdogPolicy.decide(1_000L, 0L, false, 0)
        )
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.DROP_PREWARM,
            AdaptiveTargetWatchdogPolicy.decide(2_100L, 0L, false, 1)
        )
        assertEquals(
            AdaptiveTargetWatchdogPolicy.Action.NONE,
            AdaptiveTargetWatchdogPolicy.decide(2_100L, 3L, false, 1)
        )
    }

    @Test
    fun captureFailureAggregatorThrottlesPerFrameFailures() {
        val aggregator = AdaptiveCaptureFailureAggregator()
        var summaries = 0
        // 30 failures in one second (one per frame): one summary.
        for (i in 0 until 30) {
            if (aggregator.record(
                    nowMs = 1_000L + i * 33L, reason = 0,
                    physicalId = "3", wasImageCaptured = true
                ) != null
            ) summaries++
        }
        assertEquals(1, summaries)
        val next = aggregator.record(2_100L, 0, "3", true)
        assertEquals(31L, next?.total)
        assertEquals(30L, next?.sinceLastLog)
        assertEquals(31L, next?.byPhysicalId?.get("3"))
        assertEquals(31L, aggregator.countFor("3"))
        aggregator.resetFor("3")
        assertEquals(0L, aggregator.countFor("3"))
    }



    @Test
    fun fovMappingUsesLogicalZoomAndPhysicalCropMetadata() {
        // Same sensor size/active array, focal 3/6/18 mm = 0.5/1/3x.
        fun sensor(id: String, focal: Float) = AdaptiveSensorFov(
            lensId = id, focalMm = focal,
            sensorWidthMm = 7.2f, sensorHeightMm = 5.4f,
            activeWidth = 4000, activeHeight = 3000
        )
        val uw = sensor("2", 3f)
        val main = sensor("0", 6f)
        val tele = sensor("3", 18f)
        // Logical zoom at the widest factor: UW full FOV, main/tele
        // clamp to native full FOV. Zoom=1 cropped UW to main FOV.
        assertEquals(
            0.5f,
            AdaptiveFovPolicy.logicalZoomRatioForGroup(
                listOf(0.5f, 1f, 3f), 0.5f, 10f
            ), 0.001f
        )
        assertEquals(
            1f,
            AdaptiveFovPolicy.logicalZoomRatioForGroup(
                listOf(1f, 3f), 0.5f, 10f
            ), 0.001f
        )
        // Full crop regions at physical zoom 1 map to native factors
        // in a 16:9 stream (aspect crop applied to every sensor).
        assertEquals(
            0.5f,
            AdaptiveFovPolicy.effectiveFactor(
                uw, main, 4000, 3000, 1f, 1280, 720
            )!!, 0.01f
        )
        assertEquals(
            1f,
            AdaptiveFovPolicy.effectiveFactor(
                main, main, 4000, 3000, 1f, 1280, 720
            )!!, 0.01f
        )
        assertEquals(
            3f,
            AdaptiveFovPolicy.effectiveFactor(
                tele, main, 4000, 3000, 1f, 1280, 720
            )!!, 0.01f
        )
        // UW cropped by the HAL to the main FOV (half crop width)
        // maps to 1x, so GL does not crop it again and switching to
        // main does not de-zoom.
        assertEquals(
            1f,
            AdaptiveFovPolicy.effectiveFactor(
                uw, main, 2000, 1500, 1f, 1280, 720
            )!!, 0.01f
        )
        // Physical zoom ratio in the result is honoured.
        assertEquals(
            2f,
            AdaptiveFovPolicy.effectiveFactor(
                main, main, 4000, 3000, 2f, 1280, 720
            )!!, 0.01f
        )
    }

    @Test
    fun targetChurnGateCoalescesDestinationAndSustainsPrewarm() {
        val gate = AdaptiveTargetChurnGate()
        gate.markApplied(1_000L)
        // Prewarm add right after a change: deferred by dwell and
        // by the sustained requirement, not applied on intermediates.
        var decision = gate.request(
            nowMs = 1_050L, currentTargets = setOf("0"),
            proposedTargets = setOf("0", "3"),
            visibleLensId = "0", desiredLensId = "0"
        )
        assertEquals(AdaptiveTargetChurnGate.Action.DEFER, decision.action)
        // Candidate flips during animation: sustained clock restarts.
        decision = gate.request(
            nowMs = 1_400L, currentTargets = setOf("0"),
            proposedTargets = setOf("0", "2"),
            visibleLensId = "0", desiredLensId = "0"
        )
        assertEquals(AdaptiveTargetChurnGate.Action.DEFER, decision.action)
        // Same candidate sustained past dwell: applies.
        decision = gate.request(
            nowMs = 1_700L, currentTargets = setOf("0"),
            proposedTargets = setOf("0", "2"),
            visibleLensId = "0", desiredLensId = "0"
        )
        assertEquals(AdaptiveTargetChurnGate.Action.APPLY, decision.action)
        gate.markApplied(1_700L)
        // Crossed-threshold desired sensor: only the short coalesce
        // after the previous change, then prompt.
        decision = gate.request(
            nowMs = 1_750L, currentTargets = setOf("0", "2"),
            proposedTargets = setOf("0", "3"),
            visibleLensId = "0", desiredLensId = "3"
        )
        assertEquals(AdaptiveTargetChurnGate.Action.DEFER, decision.action)
        assertTrue(decision.delayMs <= 180L)
        decision = gate.request(
            nowMs = 1_900L, currentTargets = setOf("0", "2"),
            proposedTargets = setOf("0", "3"),
            visibleLensId = "0", desiredLensId = "3"
        )
        assertEquals(AdaptiveTargetChurnGate.Action.APPLY, decision.action)
        // Returning to the current set is a no-op (reversal cancels).
        decision = gate.request(
            nowMs = 1_950L, currentTargets = setOf("0", "3"),
            proposedTargets = setOf("0", "3"),
            visibleLensId = "0", desiredLensId = "3"
        )
        assertEquals(AdaptiveTargetChurnGate.Action.NOOP, decision.action)
    }

    @Test
    fun spentSensorRestartsGroupAndNeverPrewarms() {
        val spent = setOf("2", "3")
        assertEquals(
            AdaptiveSpentSensorPolicy.Action.RESTART_GROUP,
            AdaptiveSpentSensorPolicy.decide("3", "0", spent)
        )
        assertEquals(
            AdaptiveSpentSensorPolicy.Action.NONE,
            AdaptiveSpentSensorPolicy.decide("0", "0", spent)
        )
        assertEquals(
            AdaptiveSpentSensorPolicy.Action.NONE,
            AdaptiveSpentSensorPolicy.decide("5", "0", spent)
        )
        // Spent prewarm is stripped; visible sensor remains.
        assertEquals(
            setOf("0"),
            AdaptiveSpentSensorPolicy.stripSpentPrewarm(
                setOf("0", "3"), "0", spent
            )
        )
        assertEquals(
            setOf("0", "5"),
            AdaptiveSpentSensorPolicy.stripSpentPrewarm(
                setOf("0", "5"), "0", spent
            )
        )
    }

    @Test
    fun sensorRecoveryRestartsFirstDeathAndOnlyRepeatedIsUnsupported() {
        // First death: clean restart, no unsupported verdict.
        assertEquals(
            AdaptiveSensorRecoveryPolicy.Action.RESTART_GROUP,
            AdaptiveSensorRecoveryPolicy.decide(
                nowMs = 10_000L, sensorDied = true,
                previousDeathAtMs = 0L
            )
        )
        // Second death shortly after the restart: unsupported.
        assertEquals(
            AdaptiveSensorRecoveryPolicy.Action.FALLBACK_UNSUPPORTED,
            AdaptiveSensorRecoveryPolicy.decide(
                nowMs = 40_000L, sensorDied = true,
                previousDeathAtMs = 10_000L
            )
        )
        // Death long after a stable period: restart again.
        assertEquals(
            AdaptiveSensorRecoveryPolicy.Action.RESTART_GROUP,
            AdaptiveSensorRecoveryPolicy.decide(
                nowMs = 200_000L, sensorDied = true,
                previousDeathAtMs = 10_000L
            )
        )
        // Spent return is not a death: always clean restart.
        assertEquals(
            AdaptiveSensorRecoveryPolicy.Action.RESTART_GROUP,
            AdaptiveSensorRecoveryPolicy.decide(
                nowMs = 11_000L, sensorDied = false,
                previousDeathAtMs = 10_000L
            )
        )
        // Repeated failures prove death only without frame flow.
        assertTrue(
            AdaptiveSensorRecoveryPolicy.captureFailuresProveDeath(8L, 0L)
        )
        assertFalse(
            AdaptiveSensorRecoveryPolicy.captureFailuresProveDeath(8L, 30L)
        )
        assertFalse(
            AdaptiveSensorRecoveryPolicy.captureFailuresProveDeath(3L, 0L)
        )
    }

    @Test
    fun targetCoalescerOnlyLatestPendingSetApplies() {
        val coalescer = AdaptiveTargetCoalescer()
        val first = coalescer.next()
        val second = coalescer.next()
        val third = coalescer.next()
        assertFalse(coalescer.isLatest(first))
        assertFalse(coalescer.isLatest(second))
        assertTrue(coalescer.isLatest(third))
        coalescer.invalidate()
        assertFalse(coalescer.isLatest(third))
    }

    @Test
    fun borderline26FpsGetsSecondMeasurementNotPermanentFailure() {
        val sample = AdaptivePerformanceSample(
            requestedFps = 30,
            displayedSourceFps = 26f,
            drawnFps = 26f,
            frameAgeMs = 40L,
            windowMs = 2_000L
        )
        val verdict = AdaptivePerformancePolicy.evaluateStableGroup(
            sample, mapOf("0" to 30f, "3" to 26f)
        )
        assertFalse(verdict.accepted)
        assertTrue(verdict.borderline)
        assertEquals(
            AdaptiveAcceptancePolicy.Decision.MEASURE_AGAIN,
            AdaptiveAcceptancePolicy.decide(verdict, measurement = 1)
        )
        assertEquals(
            AdaptiveAcceptancePolicy.Decision.REJECT,
            AdaptiveAcceptancePolicy.decide(verdict, measurement = 2)
        )
        assertEquals(
            AdaptiveFailureClass.TEMPORARY,
            AdaptiveFailureReason.PERFORMANCE_BORDERLINE.failureClass
        )
        assertTrue(AdaptiveAcceptancePolicy.MEASUREMENT_MS >= 2_000L)
        // Clearly slow is not borderline.
        val slow = AdaptivePerformancePolicy.evaluateStableGroup(
            sample.copy(displayedSourceFps = 20f, drawnFps = 20f),
            mapOf("0" to 20f, "3" to 20f)
        )
        assertFalse(slow.borderline)
        assertEquals(
            AdaptiveAcceptancePolicy.Decision.REJECT,
            AdaptiveAcceptancePolicy.decide(slow, measurement = 1)
        )
    }

    @Test
    fun largeGroupProofRequiresEverySensorSustained() {
        assertTrue(
            AdaptiveLargeGroupProofPolicy.evaluate(
                requestedFps = 30,
                windowMs = 800L,
                framesByLensId = mapOf("2" to 22L, "0" to 24L, "3" to 22L),
                recentLensIds = setOf("2", "0", "3")
            )
        )
        // Third sensor delivered proof frames then stalled.
        assertFalse(
            AdaptiveLargeGroupProofPolicy.evaluate(
                requestedFps = 30,
                windowMs = 800L,
                framesByLensId = mapOf("2" to 2L, "0" to 24L, "3" to 24L),
                recentLensIds = setOf("0", "3")
            )
        )
        assertFalse(
            AdaptiveLargeGroupProofPolicy.evaluate(
                requestedFps = 30,
                windowMs = 300L,
                framesByLensId = mapOf("2" to 9L, "0" to 9L, "3" to 9L),
                recentLensIds = setOf("2", "0", "3")
            )
        )
    }

    @Test
    fun recoveryKeepsDestinationPairAndDetectsStaleThirdSensor() {
        val factors = mapOf("2" to 0.5f, "0" to 1f, "3" to 3f)
        assertEquals(
            listOf("2", "0"),
            AdaptiveRecoveryPolicy.pairContaining(
                effectiveLensIds = listOf("2", "0", "3"),
                groupLensIds = listOf("2", "0", "3"),
                destinationLensId = "2",
                factorById = factors
            )
        )
        assertTrue(
            AdaptiveRecoveryPolicy.needsChainSwap(
                listOf("0", "3"), "2"
            )
        )
        assertFalse(
            AdaptiveRecoveryPolicy.needsChainSwap(
                listOf("2", "0"), "2"
            )
        )
        assertEquals(
            setOf("2"),
            AdaptiveRecoveryPolicy.staleLensIds(
                mapOf("2" to 1_500L, "0" to 20L, "3" to 30L),
                groupAgeMs = 2_000L
            )
        )
        assertTrue(
            AdaptiveRecoveryPolicy.staleLensIds(
                mapOf("2" to 1_500L, "0" to 20L),
                groupAgeMs = 500L
            ).isEmpty()
        )
    }

    @Test
    fun pairSwapKeepsMainAnchorAndReplacesOnlyPartner() {
        val factors = mapOf("2" to 0.5f, "0" to 1f, "3" to 3f)
        assertEquals(
            "0",
            AdaptiveSwapPolicy.anchorLensId(
                listOf("2", "0"), listOf("0", "3"), factors
            )
        )
        assertEquals(
            "2",
            AdaptiveSwapPolicy.partnerToReplace(
                listOf("2", "0"), listOf("0", "3"), factors
            )
        )
        assertEquals(
            "3",
            AdaptiveSwapPolicy.partnerToOpen(
                listOf("2", "0"), listOf("0", "3"), factors
            )
        )
        assertEquals(
            "0",
            AdaptiveSwapPolicy.anchorLensId(
                listOf("0", "3"), listOf("2", "0"), factors
            )
        )
        assertTrue(
            AdaptiveSwapPolicy.isSameActiveGroup(listOf("2", "0"), "2")
        )
        assertFalse(
            AdaptiveSwapPolicy.isSameActiveGroup(listOf("2", "0"), "3")
        )
    }

    @Test
    fun deferredPairChangeAscentWaitsForAnimationOrRelease() {
        // [UW, main] -> tele: live main crop completes first.
        assertEquals(
            AdaptiveDeferredDecision.DEFER,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(0.6f, 1f), 3f, AdaptiveZoomInput.ANIMATION,
                currentZoom = 2f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = false
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.EXECUTE,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(0.6f, 1f), 3f, AdaptiveZoomInput.ANIMATION,
                currentZoom = 3f, animationFinished = true,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = true
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.DEFER,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(0.6f, 1f), 3f, AdaptiveZoomInput.GESTURE,
                currentZoom = 3f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = false
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.EXECUTE,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(0.6f, 1f), 3f, AdaptiveZoomInput.GESTURE,
                currentZoom = 3f, animationFinished = false,
                gestureReleased = true, stillBelowOneMs = 0L,
                hadDeferred = true
            )
        )
    }

    @Test
    fun deferredPairChangeDescentAnimationReachesOneFirst() {
        // [main, tele] -> UW: animate live to 1x on main, then swap.
        assertEquals(
            AdaptiveDeferredDecision.DEFER,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(1f, 3f), 0.6f, AdaptiveZoomInput.ANIMATION,
                currentZoom = 1.5f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = false
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.EXECUTE,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(1f, 3f), 0.6f, AdaptiveZoomInput.ANIMATION,
                currentZoom = 1f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = true
            )
        )
    }

    @Test
    fun deferredPairChangeDescentGestureReleaseOrStillBelowOne() {
        assertEquals(
            AdaptiveDeferredDecision.DEFER,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(1f, 3f), 0.6f, AdaptiveZoomInput.GESTURE,
                currentZoom = 0.8f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 100L,
                hadDeferred = false
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.EXECUTE,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(1f, 3f), 0.6f, AdaptiveZoomInput.GESTURE,
                currentZoom = 0.8f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 200L,
                hadDeferred = true
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.EXECUTE,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(1f, 3f), 0.6f, AdaptiveZoomInput.GESTURE,
                currentZoom = 0.8f, animationFinished = false,
                gestureReleased = true, stillBelowOneMs = 0L,
                hadDeferred = true
            )
        )
        // Still above 1x never executes on the still timer.
        assertEquals(
            AdaptiveDeferredDecision.DEFER,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(1f, 3f), 0.6f, AdaptiveZoomInput.GESTURE,
                currentZoom = 1.2f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 1_000L,
                hadDeferred = false
            )
        )
    }

    @Test
    fun deferredPairChangeCancelAndPinchReturnAndLatest() {
        // Pinch returns inside the pair before the change starts.
        assertEquals(
            AdaptiveDeferredDecision.CANCEL,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(0.6f, 1f), 1f, AdaptiveZoomInput.GESTURE,
                currentZoom = 1f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = true
            )
        )
        assertEquals(
            AdaptiveDeferredDecision.IN_PAIR,
            AdaptiveDeferredPairChangePolicy.decide(
                listOf(0.6f, 1f), 0.6f, AdaptiveZoomInput.GESTURE,
                currentZoom = 0.6f, animationFinished = false,
                gestureReleased = false, stillBelowOneMs = 0L,
                hadDeferred = false
            )
        )
        assertEquals(
            "tele",
            AdaptiveDeferredPairChangePolicy.latestDestination(
                pendingLensId = "uw", latestLensId = "tele",
                latestInActivePair = false
            )
        )
        assertNull(
            AdaptiveDeferredPairChangePolicy.latestDestination(
                pendingLensId = "tele", latestLensId = "main",
                latestInActivePair = true
            )
        )
    }

    @Test
    fun queuedPhotoBehindDeferredOrRunningPairChange() {
        assertTrue(
            AdaptiveDeferredPairChangePolicy
                .queuePhotoBehindPairChange(
                    deferredPending = true,
                    pairChangeInFlight = false
                )
        )
        assertTrue(
            AdaptiveDeferredPairChangePolicy
                .queuePhotoBehindPairChange(
                    deferredPending = false,
                    pairChangeInFlight = true
                )
        )
        assertFalse(
            AdaptiveDeferredPairChangePolicy
                .queuePhotoBehindPairChange(
                    deferredPending = false,
                    pairChangeInFlight = false
                )
        )
    }

    @Test
    fun sourceTransitionGainClampAndFadeToOne() {
        val gains = AdaptiveSourceTransitionPolicy.gains(
            listOf(0.6f, 0.3f, 0.1f),
            listOf(0.3f, 0.3f, 0.3f)
        )
        assertEquals(1.4f, gains[0], 0.001f)
        assertEquals(1.0f, gains[1], 0.001f)
        assertEquals(0.7f, gains[2], 0.001f)
        assertEquals(
            1.4f,
            AdaptiveSourceTransitionPolicy.gainAt(1.4f, 0L),
            0.001f
        )
        val mid = AdaptiveSourceTransitionPolicy.gainAt(1.4f, 300L)
        assertTrue(mid in 1.1f..1.3f)
        assertEquals(
            1.0f,
            AdaptiveSourceTransitionPolicy.gainAt(1.4f, 600L),
            0.001f
        )
        // Dark/invalid means never invent a gain.
        assertEquals(
            listOf(1f, 1f, 1f),
            AdaptiveSourceTransitionPolicy.gains(
                listOf(0.01f, 0.01f, 0.01f),
                listOf(0.5f, 0.5f, 0.5f)
            )
        )
    }

    @Test
    fun sourceTransitionCrossfadeOnOffAndDuration() {
        // Off: clean cut at every elapsed time.
        assertEquals(
            1f,
            AdaptiveSourceTransitionPolicy.crossfadeAlpha(
                enabled = false, durationMs = 120, elapsedMs = 0L
            ),
            0.001f
        )
        // On, default 120 ms: 0 -> mid -> 1.
        assertEquals(
            0f,
            AdaptiveSourceTransitionPolicy.crossfadeAlpha(
                enabled = true, durationMs = 120, elapsedMs = 0L
            ),
            0.001f
        )
        val mid = AdaptiveSourceTransitionPolicy.crossfadeAlpha(
            enabled = true, durationMs = 120, elapsedMs = 60L
        )
        assertTrue(mid in 0.4f..0.6f)
        assertEquals(
            1f,
            AdaptiveSourceTransitionPolicy.crossfadeAlpha(
                enabled = true, durationMs = 120, elapsedMs = 120L
            ),
            0.001f
        )
        assertEquals(
            120, AdaptiveSourceTransitionPolicy.DEFAULT_CROSSFADE_MS
        )
        assertEquals(
            AdaptiveSourceTransitionPolicy.MIN_CROSSFADE_MS,
            AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs(1)
        )
        assertEquals(
            AdaptiveSourceTransitionPolicy.MAX_CROSSFADE_MS,
            AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs(10_000)
        )
    }

    @Test
    fun holdRevealWaitsAeAtMost250MsExtra() {
        assertFalse(
            AdaptiveSourceTransitionPolicy.revealHold(
                recentFrame = true, aeConvergedOrLocked = false,
                waitedExtraMs = 100L
            )
        )
        assertTrue(
            AdaptiveSourceTransitionPolicy.revealHold(
                recentFrame = true, aeConvergedOrLocked = true,
                waitedExtraMs = 100L
            )
        )
        assertTrue(
            AdaptiveSourceTransitionPolicy.revealHold(
                recentFrame = true, aeConvergedOrLocked = false,
                waitedExtraMs = 250L
            )
        )
        assertFalse(
            AdaptiveSourceTransitionPolicy.revealHold(
                recentFrame = false, aeConvergedOrLocked = true,
                waitedExtraMs = 250L
            )
        )
    }

    @Test
    fun diagnosticAnnotationProbe() {
        assertTrue("DIAGNOSTIC-PROBE-1130", false)
    }
}
