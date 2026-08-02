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
import kotlinx.serialization.encodeToString
import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import net.jqwik.api.constraints.LongRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.time.LocalDate

/**
 * Property-based checks for the two invariants that must never break:
 *  - policy effective intervals are exactly half-open `[from, to)`;
 *  - a local pack can only broaden the national outcome, never narrow an existing grant.
 */
class PolicyPropertyTest {
    private val engine = DecisionEngine { Hashing.sha256(AppJson.instance.encodeToString(it)) }
    private val base: LocalDate = LocalDate.parse("2026-06-01")
    private val transitionPacks: List<PolicyPack> = SeedData.BASELINE + SeedData.ROUND_TWO

    @Provide
    fun dates(): Arbitrary<LocalDate> =
        Arbitraries.integers().between(-400, 400).map { base.plusDays(it.toLong()) }

    @Provide
    fun optionalEndOffsets(): Arbitrary<Int> = Arbitraries.integers().between(1, 200)

    @Provide
    fun caseTypes(): Arbitrary<CaseType> = Arbitraries.of(CaseType::class.java)

    @Provide
    fun disabilityKinds(): Arbitrary<DisabilityKind?> =
        Arbitraries.of(DisabilityKind::class.java).injectNull(0.3)

    @Provide
    fun disabilityKindsNonNull(): Arbitrary<DisabilityKind> = Arbitraries.of(DisabilityKind::class.java)

    @Provide
    fun incomes(): Arbitrary<Long> = Arbitraries.longs().between(0, 5_000_000)

    @Provide
    fun localThresholds(): Arbitrary<Long> = Arbitraries.longs().between(200000, 1_000_000)

    @Provide
    fun certSets(): Arbitrary<Set<CertType>> =
        Arbitraries.of(CertType::class.java).set().ofMaxSize(3).map { it.toSet() }

    @Provide
    fun localNoticeKinds(): Arbitrary<Set<DisabilityKind>> =
        Arbitraries.of(DisabilityKind::class.java).set().ofMinSize(1).ofMaxSize(4).map { it.toSet() }

    /** A single-rule local income pack with an arbitrary (>= national) threshold. */
    private fun localPack(threshold: Long, certs: Set<CertType>): PolicyPack = PolicyPack(
        packId = "LOC-PROP", level = Level.LOCAL, jurisdiction = "RIVER_CITY",
        effectiveFrom = "2026-01-01", precedence = 500,
        rules = buildList {
            add(
                RuleSpec("LOC-PROP-INCOME", 1, RuleKind.INCOME_THRESHOLD, thresholdFen = threshold,
                    reasonEligible = "INCOME_WITHIN_THRESHOLD", reasonIneligible = "INCOME_EXCEEDS_THRESHOLD"),
            )
            if (certs.isNotEmpty()) {
                add(RuleSpec("LOC-PROP-CERT", 1, RuleKind.LOW_INCOME_CERTIFICATE, certificates = certs,
                    reasonEligible = "LOCAL_LOW_INCOME_CERTIFICATE"))
            }
        },
    )

    private fun pack(from: LocalDate, to: LocalDate?): PolicyPack = PolicyPack(
        packId = "P", level = Level.NATIONAL, effectiveFrom = from.toString(),
        effectiveTo = to?.toString(), precedence = 100,
        rules = listOf(RuleSpec("R", 1, RuleKind.INCOME_THRESHOLD, thresholdFen = 200000,
            reasonEligible = "INCOME_WITHIN_THRESHOLD", reasonIneligible = "INCOME_EXCEEDS_THRESHOLD")),
    )

    @Property(tries = 400)
    fun `interval membership is exactly half-open`(
        @ForAll("dates") date: LocalDate,
        @ForAll("optionalEndOffsets") span: Int,
        @ForAll("dates") from: LocalDate,
    ) {
        val to = from.plusDays(span.toLong())
        val p = pack(from, to)
        val active = p.isActiveOn(date)
        val expected = !date.isBefore(from) && date.isBefore(to)
        assertEquals(expected, active)
    }

    @Property(tries = 300)
    fun `boundary dates are honoured`(
        @ForAll("dates") from: LocalDate,
        @ForAll("optionalEndOffsets") span: Int,
    ) {
        val to = from.plusDays(span.toLong())
        val p = pack(from, to)
        assertTrue(p.isActiveOn(from), "start is inclusive")
        assertFalse(p.isActiveOn(to), "end is exclusive")
        assertFalse(p.isActiveOn(from.minusDays(1)))
        assertTrue(p.isActiveOn(to.minusDays(1)))
    }

    @Property(tries = 300)
    fun `decision at any date only uses packs active under half-open semantics`(
        @ForAll("dates") date: LocalDate,
        @ForAll("incomes") income: Long,
    ) {
        if (date.isBefore(LocalDate.parse("2026-01-01"))) return // national not yet active
        val facts = ApplicantFacts("A", "RIVER_CITY", CaseType.CIVIL, null, true, income)
        val out = engine.decide(facts, date, transitionPacks)
        out.packSelection.forEach { sel ->
            val p = transitionPacks.first { it.packId == sel.packId }
            assertTrue(p.isActiveOn(date), "pack ${sel.packId} listed but not active on $date")
        }
    }

    @Property(tries = 300)
    fun `2026-08-31 and 2026-09-01 threshold transition and certificate path`(
        @ForAll @LongRange(min = 0, max = 1_000_000) income: Long,
        @ForAll holdsCert: Boolean,
    ) {
        val certs = if (holdsCert) setOf(CertType.LOW_INCOME_A) else emptySet()
        val facts = ApplicantFacts("A", "RIVER_CITY", CaseType.CIVIL, null, true, income, certs)
        val d0831 = engine.decide(facts, LocalDate.parse("2026-08-31"), transitionPacks)
        val d0901 = engine.decide(facts, LocalDate.parse("2026-09-01"), transitionPacks)
        // On 08-31 threshold is 280000; on 09-01 it is 320000. Certificate short-circuits on 09-01.
        assertEquals(income <= 280000, d0831.eligible && d0831.reasonCode == "INCOME_WITHIN_THRESHOLD")
        if (holdsCert) {
            assertTrue(d0901.eligible)
            assertEquals("LOCAL_LOW_INCOME_CERTIFICATE", d0901.reasonCode)
        } else {
            assertEquals(income <= 320000, d0901.eligible)
        }
    }

    @Property(tries = 400)
    fun `a local pack never narrows the national outcome`(
        @ForAll("caseTypes") caseType: CaseType,
        @ForAll("disabilityKinds") disability: DisabilityKind?,
        @ForAll fixedIncome: Boolean,
        @ForAll("incomes") income: Long,
        @ForAll("localThresholds") localThreshold: Long,
        @ForAll("certSets") certs: Set<CertType>,
        @ForAll("certSets") heldCerts: Set<CertType>,
    ) {
        val facts = ApplicantFacts("A", "RIVER_CITY", caseType, disability, fixedIncome, income, heldCerts)
        val date = LocalDate.parse("2026-06-01")
        val nationalOnly = listOf(SeedData.NATIONAL)
        // Local threshold constrained to be >= national so it can only broaden income eligibility.
        val withLocal = nationalOnly + localPack(maxOf(localThreshold, 200000), certs)
        val n = engine.decide(facts, date, nationalOnly)
        val l = engine.decide(facts, date, withLocal)
        if (n.eligible) assertTrue(l.eligible, "local pack narrowed a national grant: $n -> $l")
    }

    @Property(tries = 300)
    fun `a local criminal-notice clause never narrows national coverage and only broadens it`(
        @ForAll("disabilityKindsNonNull") disability: DisabilityKind,
        @ForAll("localNoticeKinds") localKinds: Set<DisabilityKind>,
    ) {
        val facts = ApplicantFacts("A", "RIVER_CITY", CaseType.CRIMINAL_NOTICE, disability, true, 9_000_000)
        val date = LocalDate.parse("2026-06-01")
        val nationalOnly = listOf(SeedData.NATIONAL)
        val localClause = PolicyPack(
            packId = "LOC-NOTICE", level = Level.LOCAL, jurisdiction = "RIVER_CITY",
            effectiveFrom = "2026-01-01", precedence = 999,
            rules = listOf(RuleSpec("LOC-NOTICE-R", 1, RuleKind.CRIMINAL_NOTICE_COVERAGE,
                disabilityKinds = localKinds, reasonEligible = "CRIMINAL_NOTICE_COVERED")),
        )
        val n = engine.decide(facts, date, nationalOnly)
        val l = engine.decide(facts, date, nationalOnly + localClause)
        if (n.eligible) assertTrue(l.eligible, "local clause narrowed national notice coverage")
        val nationalKinds = setOf(DisabilityKind.VISION, DisabilityKind.HEARING, DisabilityKind.SPEECH)
        if (disability in nationalKinds || disability in localKinds) assertTrue(l.eligible)
    }
}
