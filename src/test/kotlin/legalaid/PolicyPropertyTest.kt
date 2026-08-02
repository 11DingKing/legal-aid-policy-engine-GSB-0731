package legalaid

import legalaid.engine.DecisionEngine
import legalaid.api.ApiException
import legalaid.api.PolicyPackImport
import legalaid.api.PolicyPackValidator
import legalaid.api.RuleImport
import legalaid.db.Database
import legalaid.db.ImportResult
import legalaid.db.PolicyRepository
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
import net.jqwik.api.constraints.IntRange
import net.jqwik.api.constraints.LongRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.nio.file.Files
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

    // ---- Round-2 combination properties: import conflict, cert duplicates, boundary + broaden. ----

    /** Fresh, migrated, empty repository backed by a temp SQLite file. */
    private fun tempRepo(): PolicyRepository {
        val dir = Files.createTempDirectory("legalaid-prop").toFile()
        dir.deleteOnExit()
        val db = Database("jdbc:sqlite:${File(dir, "prop.db").absolutePath}")
        db.migrate()
        return PolicyRepository(db)
    }

    private fun racePack(precedence: Int, threshold: Long) = PolicyPackValidator.validate(
        PolicyPackImport(
            packId = "LOC-RIVER-2026-02", level = "LOCAL", jurisdiction = "RIVER_CITY",
            effectiveFrom = "2026-09-01", effectiveTo = null, precedence = precedence, supersedes = "LOC-RIVER-2026-01",
            rules = listOf(
                RuleImport("LOC-RIVER-INCOME-2026-02", 1, "INCOME_THRESHOLD", emptyList(), threshold, emptyList(),
                    "INCOME_WITHIN_THRESHOLD", "INCOME_EXCEEDS_THRESHOLD"),
                RuleImport("LOC-RIVER-CERT-2026-02", 1, "LOW_INCOME_CERTIFICATE", emptyList(), null, listOf("LOW_INCOME_A"),
                    "LOCAL_LOW_INCOME_CERTIFICATE", null),
            ),
        ),
    )

    @Property(tries = 60)
    fun `re-importing the same pack id is idempotent for identical content and rejected when it diverges`(
        @ForAll @IntRange(min = 200, max = 260) precedence: Int,
        @ForAll @LongRange(min = 300000, max = 400000) threshold: Long,
    ) {
        val repo = tempRepo()
        val first = repo.insert(racePack(precedence, threshold))
        assertTrue(first is ImportResult.Created)
        val effectiveHash = first.contentHash

        // Byte-identical re-import is always an idempotent no-op returning the same hash.
        val again = repo.insert(racePack(precedence, threshold))
        assertTrue(again is ImportResult.Unchanged)
        assertEquals(effectiveHash, again.contentHash)

        // Any diverging content for the same pack_id is rejected; the stored hash never changes.
        val divergedPrecedence = repo.runCatching { insert(racePack(precedence + 1, threshold)) }
        val divergedThreshold = repo.runCatching { insert(racePack(precedence, threshold + 1)) }
        listOf(divergedPrecedence, divergedThreshold).forEach { r ->
            val e = r.exceptionOrNull()
            assertTrue(e is ApiException && e.code == "PACK_CONFLICT", "diverging re-import must 409")
        }
        assertEquals(effectiveHash, repo.find("LOC-RIVER-2026-02")!!.second)
        assertEquals(1, repo.list().count { it.pack.packId == "LOC-RIVER-2026-02" })
    }

    @Provide
    fun certLists(): Arbitrary<List<String>> =
        Arbitraries.of("LOW_INCOME_A", "LOW_INCOME_B", "SUBSISTENCE_ALLOWANCE").list().ofMinSize(1).ofMaxSize(6)

    @Property(tries = 100)
    fun `a rule with duplicate certificates is always rejected, distinct sets are accepted`(
        @ForAll("certLists") certs: List<String>,
    ) {
        val body = PolicyPackImport(
            packId = "CERT-PROP", level = "LOCAL", jurisdiction = "RIVER_CITY",
            effectiveFrom = "2026-09-01", precedence = 210,
            rules = listOf(RuleImport("R", 1, "LOW_INCOME_CERTIFICATE", emptyList(), null, certs,
                "LOCAL_LOW_INCOME_CERTIFICATE", null)),
        )
        val hasDuplicate = certs.size != certs.toSet().size
        val result = runCatching { PolicyPackValidator.validate(body) }
        if (hasDuplicate) {
            val e = result.exceptionOrNull()
            assertTrue(e is ApiException && e.code == "VALIDATION_ERROR" &&
                e.details.any { it.code == "DUPLICATE" }, "duplicate certificates must be rejected")
        } else {
            assertTrue(result.isSuccess, "distinct certificate sets must validate")
        }
    }

    @Property(tries = 300)
    fun `08-31 uses the 280000 threshold and 09-01 uses 320000 with the certificate path broadening`(
        @ForAll @LongRange(min = 0, max = 1_000_000) income: Long,
        @ForAll holdsCertA: Boolean,
    ) {
        // Combination of the date boundary and "local only broadens": on 09-01 the round-2 pack must
        // never make an 08-31-eligible applicant ineligible, and the certificate is a pure broadening.
        val certs = if (holdsCertA) setOf(CertType.LOW_INCOME_A) else emptySet()
        val facts = ApplicantFacts("A", "RIVER_CITY", CaseType.CIVIL, null, true, income, certs)
        val d0831 = engine.decide(facts, LocalDate.parse("2026-08-31"), transitionPacks)
        val d0901 = engine.decide(facts, LocalDate.parse("2026-09-01"), transitionPacks)

        assertEquals(280000L, d0831.appliedThresholdFen)
        // The 09-01 threshold (320000) never narrows the 08-31 result; certificate broadens further.
        if (d0831.eligible) assertTrue(d0901.eligible, "round-2 pack narrowed a prior grant")
        if (holdsCertA) {
            assertTrue(d0901.eligible)
            assertEquals("LOCAL_LOW_INCOME_CERTIFICATE", d0901.reasonCode)
        } else {
            assertEquals(income <= 320000, d0901.eligible)
            if (d0901.eligible) assertEquals(320000L, d0901.appliedThresholdFen)
        }
    }

    @Property(tries = 400)
    fun `an arbitrary higher local income threshold only broadens the national income result`(
        @ForAll @LongRange(min = 0, max = 2_000_000) income: Long,
        @ForAll @LongRange(min = 200000, max = 2_000_000) localThreshold: Long,
    ) {
        // National threshold is 200000; a local threshold >= 200000 may only broaden eligibility.
        val facts = ApplicantFacts("A", "RIVER_CITY", CaseType.CIVIL, null, true, income)
        val date = LocalDate.parse("2026-06-01")
        val nationalOnly = listOf(SeedData.NATIONAL)
        val withLocal = nationalOnly + localPack(maxOf(localThreshold, 200000), emptySet())
        val n = engine.decide(facts, date, nationalOnly)
        val l = engine.decide(facts, date, withLocal)
        if (n.eligible) assertTrue(l.eligible, "higher local threshold narrowed a national grant")
    }
}
