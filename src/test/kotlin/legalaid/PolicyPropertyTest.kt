package legalaid

import legalaid.engine.DecisionEngine
import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.Level
import legalaid.model.PolicyPack
import legalaid.model.RuleKind
import legalaid.model.RuleSpec
import legalaid.seed.SeedData
import legalaid.support.AppJson
import legalaid.support.Hashing
import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Property-based tests (jqwik, runs on the JUnit platform) for the two invariants
 * that are easy to break with example tests alone:
 *  1. Effective intervals are half-open [effectiveFrom, effectiveTo), null end = open.
 *  2. A local pack may broaden but never narrow the national decision.
 */
class PolicyPropertyTest {

    private val engine = DecisionEngine { pack ->
        Hashing.sha256(AppJson.instance.encodeToString(PolicyPack.serializer(), pack))
    }

    private val base: LocalDate = LocalDate.of(2025, 6, 1)

    @Provide
    fun dates(): Arbitrary<LocalDate> =
        Arbitraries.integers().between(0, 1400).map { base.plusDays(it.toLong()) }

    @Provide
    fun optionalEndOffsets(): Arbitrary<Int?> =
        Arbitraries.integers().between(1, 700).injectNull(0.3)

    @Property(tries = 300)
    fun `interval membership is exactly half-open`(
        @ForAll("dates") from: LocalDate,
        @ForAll("optionalEndOffsets") endOffset: Int?,
        @ForAll("dates") probe: LocalDate,
    ) {
        val pack = pack(from, endOffset?.let { from.plusDays(it.toLong()) })
        val expected = !probe.isBefore(from) && (endOffset == null || probe.isBefore(from.plusDays(endOffset.toLong())))
        assertEquals(expected, pack.isActiveOn(probe))
    }

    @Property(tries = 200)
    fun `boundary dates are honoured`(
        @ForAll("dates") from: LocalDate,
        @ForAll("optionalEndOffsets") endOffset: Int?,
    ) {
        val pack = pack(from, endOffset?.let { from.plusDays(it.toLong()) })
        assertTrue(pack.isActiveOn(from), "effectiveFrom is inclusive")
        if (endOffset != null) {
            assertFalse(pack.isActiveOn(from.plusDays(endOffset.toLong())), "effectiveTo is exclusive")
            assertFalse(pack.isActiveOn(from.plusDays(endOffset + 500L)), "after the interval")
        } else {
            assertTrue(pack.isActiveOn(from.plusYears(50)), "open-ended pack never expires")
        }
    }

    @Provide
    fun caseTypes(): Arbitrary<CaseType> = Arbitraries.of(CaseType::class.java)

    @Provide
    fun disabilityKinds(): Arbitrary<DisabilityKind?> =
        Arbitraries.of(DisabilityKind::class.java).injectNull(0.15)

    @Provide
    fun incomes(): Arbitrary<Long> =
        Arbitraries.longs().between(0, 1_000_000)

    @Provide
    fun localThresholds(): Arbitrary<Long> =
        // deliberately spans below/equal/above the national threshold to probe narrowing attempts
        Arbitraries.of(0L, 100_000L, 199_999L, 200_000L, 200_001L, 280_000L, 500_000L, 900_000L)
            .flatMap { edge -> Arbitraries.integers().between(-5, 5).map { (edge + it).coerceAtLeast(0) } }

    @Provide
    fun certSets(): Arbitrary<Set<CertType>> =
        Arbitraries.of(CertType::class.java).set().ofMaxSize(2)

    @Provide
    fun disabilityKindsNonNull(): Arbitrary<DisabilityKind> = Arbitraries.of(DisabilityKind::class.java)

    @Provide
    fun localNoticeKinds(): Arbitrary<Set<DisabilityKind>> =
        Arbitraries.of(DisabilityKind::class.java).set().ofMaxSize(4)

    private fun localPack(threshold: Long, certs: Set<CertType>): PolicyPack = PolicyPack(
        packId = "LOC-RIVER-PROP",
        level = Level.LOCAL,
        jurisdiction = "RIVER_CITY",
        effectiveFrom = "2026-03-01",
        effectiveTo = null,
        precedence = 200,
        rules = buildList {
            add(RuleSpec("LOC-PROP-INCOME", 1, RuleKind.INCOME_THRESHOLD, thresholdFen = threshold,
                reasonEligible = "INCOME_WITHIN_THRESHOLD", reasonIneligible = "INCOME_EXCEEDS_THRESHOLD"))
            if (certs.isNotEmpty()) {
                add(RuleSpec("LOC-PROP-CERT", 1, RuleKind.LOW_INCOME_CERTIFICATE, certificates = certs,
                    reasonEligible = "LOCAL_LOW_INCOME_CERTIFICATE"))
            }
        },
    )

    private fun pack(from: LocalDate, to: LocalDate?) = PolicyPack(
        packId = "P", level = Level.NATIONAL, effectiveFrom = from.toString(),
        effectiveTo = to?.toString(), precedence = 100,
        rules = listOf(RuleSpec("R", 1, RuleKind.INCOME_THRESHOLD, thresholdFen = 1, reasonEligible = "OK")),
    )

    @Property(tries = 400)
    fun `a local pack never narrows the national outcome`(
        @ForAll("caseTypes") caseType: CaseType,
        @ForAll("disabilityKinds") disabilityKind: DisabilityKind?,
        @ForAll fixedIncome: Boolean,
        @ForAll("incomes") income: Long,
        @ForAll("localThresholds") localThreshold: Long,
        @ForAll("certSets") localCerts: Set<CertType>,
        @ForAll("certSets") heldCerts: Set<CertType>,
    ) {
        val facts = ApplicantFacts("APP-P", "RIVER_CITY", caseType, disabilityKind, fixedIncome, income, heldCerts)
        val date = LocalDate.of(2026, 6, 1)

        val nationalOnly = engine.decide(facts, date, listOf(SeedData.NATIONAL))
        val withLocal = engine.decide(facts, date, listOf(SeedData.NATIONAL, localPack(localThreshold, localCerts)))

        // broadening-only: adding a local pack can flip ineligible -> eligible but never back
        if (nationalOnly.eligible) {
            assertTrue(withLocal.eligible, "local pack narrowed a national grant: $facts local=$localThreshold")
            assertEquals(nationalOnly.reasonCode, withLocal.reasonCode, "national grant reason must stay stable")
            assertEquals(nationalOnly.decisivePackId, withLocal.decisivePackId)
        }
        if (!withLocal.eligible) {
            assertFalse(nationalOnly.eligible, "local pack revoked a national grant: $facts")
        }
        // determinism: same inputs, same outcome and reason
        val again = engine.decide(facts, date, listOf(SeedData.NATIONAL, localPack(localThreshold, localCerts)))
        assertEquals(withLocal.eligible, again.eligible)
        assertEquals(withLocal.reasonCode, again.reasonCode)
        assertEquals(withLocal.trace.map { it.ruleId to it.outcome }, again.trace.map { it.ruleId to it.outcome })
    }

    @Property(tries = 300)
    fun `decision at any date only uses packs active under half-open semantics`(
        @ForAll("dates") probe: LocalDate,
        @ForAll("incomes") income: Long,
    ) {
        val facts = ApplicantFacts("APP-D", "RIVER_CITY", CaseType.CIVIL, DisabilityKind.MOBILITY, true, income, emptySet())
        val packs = listOf(SeedData.NATIONAL, SeedData.LOCAL_RIVER_2026_01, SeedData.LOCAL_RIVER_2026_02)
        if (probe.isBefore(LocalDate.of(2026, 1, 1))) return // no national coverage: 422 path, not this property
        val out = engine.decide(facts, probe, packs)
        // every selected pack must be active on the probe date under half-open semantics
        out.packSelection.filter { it.selected }.forEach { sel ->
            val pack = packs.first { it.packId == sel.packId }
            assertTrue(pack.isActiveOn(probe), "${pack.packId} selected outside its interval at $probe")
        }
        // exactly one pack per applicable scope is selected even where intervals overlap
        val selectedLocals = out.packSelection.filter { it.selected && it.level == Level.LOCAL }
        assertTrue(selectedLocals.size <= 1, "overlapping local packs must collapse to one winner")
    }

    private val transitionPacks =
        listOf(SeedData.NATIONAL, SeedData.LOCAL_RIVER_2026_01, SeedData.LOCAL_RIVER_2026_02)

    @Property(tries = 300)
    fun `2026-08-31 and 2026-09-01 threshold transition and certificate path`(
        @ForAll("incomes") income: Long,
        @ForAll holdsCert: Boolean,
    ) {
        val certs = if (holdsCert) setOf(CertType.LOW_INCOME_A) else emptySet()
        val facts = ApplicantFacts("APP-T", "RIVER_CITY", CaseType.CIVIL, DisabilityKind.MOBILITY, true, income, certs)

        val before = engine.decide(facts, LocalDate.of(2026, 8, 31), transitionPacks)
        val after = engine.decide(facts, LocalDate.of(2026, 9, 1), transitionPacks)

        // 2026-08-31 is governed by LOC-RIVER-2026-01 (threshold 280000, no certificate rule)
        assertEquals(income <= 280_000, before.eligible,
            "income=$income decided under the wrong pack on 2026-08-31")
        // 2026-09-01 is governed by LOC-RIVER-2026-02 (threshold 320000 + LOW_INCOME_A path)
        assertEquals(holdsCert || income <= 320_000, after.eligible,
            "income=$income cert=$holdsCert decided under the wrong pack on 2026-09-01")
        // round-2 can only broaden round-1, never narrow it
        if (before.eligible) {
            assertTrue(after.eligible, "round-2 pack narrowed the 2026-08-31 outcome for income=$income")
            // without a certificate the decisive path is unchanged, so the reason stays stable;
            // with LOW_INCOME_A the certificate path legitimately becomes decisive on 2026-09-01
            if (!holdsCert) {
                assertEquals(before.reasonCode, after.reasonCode,
                    "reason code must stay stable across the pack transition for income=$income")
            }
        }
        // each side of the boundary resolves to the pack effective on that date
        assertEquals("LOC-RIVER-2026-01",
            before.packSelection.first { it.selected && it.level == Level.LOCAL }.packId)
        assertEquals("LOC-RIVER-2026-02",
            after.packSelection.first { it.selected && it.level == Level.LOCAL }.packId)
    }

    @Property(tries = 300)
    fun `a local criminal-notice clause never narrows national coverage and only broadens it`(
        @ForAll("disabilityKindsNonNull") kind: DisabilityKind,
        @ForAll("localNoticeKinds") localKinds: Set<DisabilityKind>,
    ) {
        // narrow clause effective on the same date as the national pack, active local scope
        val clause = SeedData.LOCAL_NARROW_NOTICE.copy(
            packId = "LOC-RIVER-PROP-NARROW",
            rules = listOf(
                RuleSpec(
                    "LOC-PROP-NOTICE", 1, RuleKind.CRIMINAL_NOTICE_COVERAGE,
                    disabilityKinds = localKinds, reasonEligible = "CRIMINAL_NOTICE_COVERED",
                ),
            ),
        )
        val facts = ApplicantFacts("APP-N", "RIVER_CITY", CaseType.CRIMINAL_NOTICE, kind, true, 900_000, emptySet())
        val date = LocalDate.of(2026, 2, 1)
        val out = engine.decide(facts, date, listOf(SeedData.NATIONAL, clause))

        val nationalCovers = kind in SeedData.NATIONAL.rules
            .first { it.kind == RuleKind.CRIMINAL_NOTICE_COVERAGE }.disabilityKinds
        if (nationalCovers) {
            assertTrue(out.eligible, "local clause $localKinds narrowed national coverage of $kind")
            assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
            assertEquals("NAT-2026-01", out.decisivePackId,
                "decisive pack must remain the national one even under higher local precedence games")
        } else {
            // local may broaden: coverage exactly when the clause adds a kind national lacks
            assertEquals(kind in localKinds, out.eligible,
                "local clause $localKinds produced unexpected outcome for $kind")
        }
    }
}
