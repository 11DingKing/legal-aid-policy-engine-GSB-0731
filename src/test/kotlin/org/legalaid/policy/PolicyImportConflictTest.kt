package org.legalaid.policy

import org.legalaid.domain.*
import org.legalaid.newTestEnv
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PolicyImportConflictTest {

    private lateinit var env: org.legalaid.TestEnv

    @BeforeTest
    fun setUp() {
        env = newTestEnv()
    }

    @AfterTest
    fun tearDown() = env.close()

    private fun localPack(
        id: String,
        version: Int = 0,
        threshold: Long = 300000L,
        precedence: Int = 500,
        effectiveFrom: String = "2030-01-01"
    ) = PolicyPack(
        id = id,
        version = version,
        scope = PolicyScope.LOCAL,
        jurisdiction = "RIVER_CITY",
        precedence = precedence,
        effectiveFrom = effectiveFrom,
        effectiveTo = null,
        succeeds = null,
        rules = listOf(
            RuleDef("$id-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = threshold))
        ),
        importedAt = "",
        contentHash = ""
    )

    @Test
    fun `same explicit version with different content rejects second import with conflict`() {
        val first = env.policyRepo.importPack(localPack("LOC-CONFLICT", version = 7, threshold = 300000L))
        assertEquals(7, first.version)

        val ex = assertFailsWith<PolicyConflictException> {
            env.policyRepo.importPack(localPack("LOC-CONFLICT", version = 7, threshold = 400000L))
        }
        assertEquals(7, ex.requestedVersion)

        val all = env.policyRepo.allPacks().filter { it.id == "LOC-CONFLICT" }
        assertEquals(1, all.size, "Only one content hash may exist for version 7")
        assertEquals(300000L, all.single().rules.single().parameters.thresholdFen)
    }

    @Test
    fun `same explicit version with identical content is idempotent`() {
        val first = env.policyRepo.importPack(localPack("LOC-IDEM", version = 3, threshold = 300000L))
        val second = env.policyRepo.importPack(localPack("LOC-IDEM", version = 3, threshold = 300000L))
        assertEquals(first.version, second.version)
        assertEquals(first.contentHash, second.contentHash)
        val rows = env.policyRepo.allPacks().count { it.id == "LOC-IDEM" }
        assertEquals(1, rows)
    }

    @Test
    fun `concurrent imports of same explicit version with different content leave exactly one valid hash`() {
        val n = 8
        val executor = Executors.newFixedThreadPool(n)
        val start = CountDownLatch(1)
        val done = CountDownLatch(n)
        val successes = AtomicInteger(0)
        val conflicts = AtomicInteger(0)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())

        repeat(n) { i ->
            val threshold = 300000L + i * 1000L
            executor.submit {
                try {
                    start.await()
                    env.policyRepo.importPack(
                        localPack("LOC-RACE", version = 9, threshold = threshold)
                    )
                    successes.incrementAndGet()
                } catch (e: PolicyConflictException) {
                    conflicts.incrementAndGet()
                } catch (e: Throwable) {
                    synchronized(errors) { errors += e }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        done.await()
        executor.shutdown()

        assertTrue(errors.isEmpty(), "Unexpected errors: ${errors.map { it.message }}")
        assertEquals(1, successes.get(), "Exactly one import must win")
        assertEquals(n - 1, conflicts.get(), "All other imports must conflict")

        val rows = env.policyRepo.allPacks().filter { it.id == "LOC-RACE" && it.version == 9 }
        assertEquals(1, rows.size, "Only one row for version 9")
        val winningThreshold = rows.single().rules.single().parameters.thresholdFen!!
        assertTrue(winningThreshold in 300000L..307000L)
    }

    @Test
    fun `concurrent imports of same explicit version with identical content all return same version`() {
        val n = 8
        val executor = Executors.newFixedThreadPool(n)
        val start = CountDownLatch(1)
        val done = CountDownLatch(n)
        val versions = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val hashes = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())

        repeat(n) {
            executor.submit {
                try {
                    start.await()
                    val p = env.policyRepo.importPack(
                        localPack("LOC-RACE-IDEM", version = 4, threshold = 300000L)
                    )
                    versions += p.version
                    hashes += p.contentHash
                } catch (e: Throwable) {
                    synchronized(errors) { errors += e }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        done.await()
        executor.shutdown()

        assertTrue(errors.isEmpty(), "Unexpected errors: ${errors.map { it.message }}")
        assertEquals(setOf(4), versions)
        assertEquals(1, hashes.size)
        val rows = env.policyRepo.allPacks().count { it.id == "LOC-RACE-IDEM" }
        assertEquals(1, rows)
    }

    @Test
    fun `auto-versioned concurrent imports with different content each get distinct append-only versions`() {
        val n = 4
        val executor = Executors.newFixedThreadPool(n)
        val start = CountDownLatch(1)
        val done = CountDownLatch(n)
        val versions = java.util.Collections.synchronizedList(mutableListOf<Int>())

        repeat(n) { i ->
            executor.submit {
                try {
                    start.await()
                    val p = env.policyRepo.importPack(
                        localPack("LOC-AUTO", version = 0, threshold = 300000L + i * 1000L)
                    )
                    versions += p.version
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        done.await()
        executor.shutdown()

        val distinct = versions.toSet()
        assertEquals(n, distinct.size, "Each concurrent import must get a unique version")
    }

    @Test
    fun `duplicate rule ids within a pack are rejected`() {
        val pack = localPack("LOC-DUP-RULE").copy(
            rules = listOf(
                RuleDef("DUP", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 300000L)),
                RuleDef("DUP", RuleType.LOW_INCOME_CERTIFICATE, RuleParameters(certificateType = "LOW_INCOME_A"))
            )
        )
        val ex = assertFailsWith<PolicyImportException> { env.policyRepo.importPack(pack) }
        assertTrue(ex.message!!.contains("Duplicate rule ids", ignoreCase = true))
    }

    @Test
    fun `duplicate low-income certificate types within a pack are rejected`() {
        val pack = localPack("LOC-DUP-CERT").copy(
            rules = listOf(
                RuleDef("C1", RuleType.LOW_INCOME_CERTIFICATE, RuleParameters(certificateType = "LOW_INCOME_A")),
                RuleDef("C2", RuleType.LOW_INCOME_CERTIFICATE, RuleParameters(certificateType = "LOW_INCOME_A"))
            )
        )
        val ex = assertFailsWith<PolicyImportException> { env.policyRepo.importPack(pack) }
        assertTrue(ex.message!!.contains("Duplicate low-income certificate", ignoreCase = true))
    }

    @Test
    fun `local clause effective same day as national that removes VISION criminal coverage is rejected`() {
        val narrowing = PolicyPack(
            id = "LOC-NARROW-CRIM",
            version = 0,
            scope = PolicyScope.LOCAL,
            jurisdiction = "RIVER_CITY",
            precedence = 500,
            effectiveFrom = "2026-01-01",
            effectiveTo = null,
            succeeds = null,
            rules = listOf(
                RuleDef(
                    "NARROW-CRIM",
                    RuleType.CRIMINAL_NOTICE,
                    RuleParameters(
                        coveredDisabilityKinds = listOf(DisabilityKind.HEARING, DisabilityKind.SPEECH),
                        coveredCaseTypes = listOf(CaseType.CRIMINAL_NOTICE)
                    )
                )
            ),
            importedAt = "",
            contentHash = ""
        )
        val ex = assertFailsWith<PolicyImportException> { env.policyRepo.importPack(narrowing) }
        assertTrue(ex.message!!.contains("VISION", ignoreCase = true))
        assertTrue(ex.message!!.contains("broaden", ignoreCase = true))
    }

    @Test
    fun `local clause that broadens criminal coverage to MOBILITY is accepted and national VISION still covered`() {
        val broadening = PolicyPack(
            id = "LOC-BROADEN-CRIM",
            version = 0,
            scope = PolicyScope.LOCAL,
            jurisdiction = "RIVER_CITY",
            precedence = 500,
            effectiveFrom = "2026-01-01",
            effectiveTo = null,
            succeeds = null,
            rules = listOf(
                RuleDef(
                    "BROADEN-CRIM",
                    RuleType.CRIMINAL_NOTICE,
                    RuleParameters(
                        coveredDisabilityKinds = listOf(
                            DisabilityKind.VISION,
                            DisabilityKind.HEARING,
                            DisabilityKind.SPEECH,
                            DisabilityKind.MOBILITY
                        ),
                        coveredCaseTypes = listOf(CaseType.CRIMINAL_NOTICE)
                    )
                )
            ),
            importedAt = "",
            contentHash = ""
        )
        val imported = env.policyRepo.importPack(broadening)
        assertEquals(1, imported.version)

        val visionFacts = ApplicantFacts(
            applicationId = "VISION-STILL-COVERED",
            jurisdiction = "RIVER_CITY",
            disabilityKind = "VISION",
            hasDisability = true,
            fixedIncome = true,
            monthlyIncomeFen = 9_000_000L,
            caseType = "CRIMINAL_NOTICE"
        )
        val visionOutcome = env.engine.decide(visionFacts, "2026-06-01")
        assertEquals(DecisionResult.ELIGIBLE, visionOutcome.result)
        assertEquals(ReasonCode.CRIMINAL_NOTICE_COVERED, visionOutcome.reasonCode)

        val mobilityFacts = visionFacts.copy(applicationId = "MOBILITY-NOW-COVERED", disabilityKind = "MOBILITY")
        val mobilityOutcome = env.engine.decide(mobilityFacts, "2026-06-01")
        assertEquals(DecisionResult.ELIGIBLE, mobilityOutcome.result)
        assertEquals(ReasonCode.CRIMINAL_NOTICE_COVERED, mobilityOutcome.reasonCode)
    }

    @Test
    fun `national criminal grant cannot be narrowed by a local income ineligible conclusion`() {
        val facts = ApplicantFacts(
            applicationId = "NATIONAL-WINS",
            jurisdiction = "RIVER_CITY",
            disabilityKind = "VISION",
            hasDisability = true,
            fixedIncome = true,
            monthlyIncomeFen = 9_000_000L,
            caseType = "CRIMINAL_NOTICE"
        )
        val outcome = env.engine.decide(facts, "2026-09-01")
        assertEquals(DecisionResult.ELIGIBLE, outcome.result)
        assertEquals(ReasonCode.CRIMINAL_NOTICE_COVERED, outcome.reasonCode)
        val localIncome = outcome.trace.first { it.ruleId == "LOC-RIVER-THRESHOLD-02" }
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, localIncome.reasonCode)
    }
}
