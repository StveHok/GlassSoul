package wtf.mahdi.glassesconnect.soul.memory

import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min

/**
 * Pure-Kotlin Chinese/English FTS tokenizer, Jaccard similarity, temporal living-memory decay,
 * and recall candidate scorer matching PC `app/services/memory/store.py` algorithms.
 */
object FtsTokenizer {
    private val TOKEN_RUN_RE = Regex("[\\u4e00-\\u9fff\\u3400-\\u4dbf]+|[a-z0-9]+")
    private val CJK_RUN_RE = Regex("^[\\u4e00-\\u9fff\\u3400-\\u4dbf]+$")
    private val DEDUPE_STRIP_RE = Regex("[\\s，。！？、,.!?；;：:\"'“”‘’]+")

    private val CJK_STOPWORDS: Set<Char> =
        "我你他她它的了吗呢啊呀吧哦嗯是在有这那哪么什啥帮请把给和与就都也还很太着得地个".toSet()

    private val EN_STOPWORDS: Set<String> = setOf(
        "a", "an", "the", "is", "am", "are", "was", "were", "be",
        "to", "of", "in", "on", "at", "for", "by", "with",
        "i", "me", "my", "you", "your", "it", "its", "this", "that",
        "what", "where", "when", "who", "did", "do", "does",
    )

    data class ExtractedTokens(
        val allTokens: List<String>,
        val strongTokens: List<String>,
    )

    data class QueryTerms(
        val orderedTerms: List<String>,
        val strongTerms: List<String>,
    )

    /**
     * Extract (allTokens, strongTokens) from mixed Chinese/English text.
     * - CJK runs produce unigrams + adjacent bigrams.
     * - ASCII alphanumeric runs produce lowercased word tokens.
     * - `strongTokens` are CJK bigrams with both chars non-stopwords plus non-stopword ASCII words.
     */
    fun extractTokens(text: String?): ExtractedTokens {
        val lowered = text.orEmpty().lowercase(Locale.US)
        val allTokens = ArrayList<String>()
        val strongTokens = ArrayList<String>()

        for (match in TOKEN_RUN_RE.findAll(lowered)) {
            val run = match.value
            if (CJK_RUN_RE.matches(run)) {
                val n = run.length
                for (i in 0 until n) {
                    allTokens.add(run[i].toString())
                }
                for (i in 0 until (n - 1)) {
                    val bg = run.substring(i, i + 2)
                    allTokens.add(bg)
                    if (bg[0] !in CJK_STOPWORDS && bg[1] !in CJK_STOPWORDS) {
                        strongTokens.add(bg)
                    }
                }
            } else {
                allTokens.add(run)
                if (run !in EN_STOPWORDS) {
                    strongTokens.add(run)
                }
            }
        }
        return ExtractedTokens(allTokens = allTokens, strongTokens = strongTokens)
    }

    /**
     * Pure-Kotlin tokenizer for SQLite FTS4 indexing (CJK unigrams + bigrams + lowercased ASCII words).
     */
    fun tokenizeForFts(text: String?): String = extractTokens(text).allTokens.joinToString(" ")

    /**
     * Extract ordered unique query terms and strong terms for FTS4 MATCH and recall overlap scoring.
     */
    fun extractQueryTerms(query: String?): QueryTerms {
        val (allTokens, strongTokens) = extractTokens(query)
        val seen = LinkedHashSet<String>()
        val strongUnique = ArrayList<String>()
        for (tok in strongTokens) {
            if (seen.add(tok)) {
                strongUnique.add(tok)
            }
        }

        val fallbackUnique = ArrayList<String>()
        for (tok in allTokens) {
            if (tok in seen) continue
            when {
                tok.length == 1 -> {
                    val ch = tok[0]
                    if (ch in CJK_STOPWORDS || tok in EN_STOPWORDS) continue
                }
                CJK_RUN_RE.matches(tok) -> {
                    if (tok[0] in CJK_STOPWORDS && tok[1] in CJK_STOPWORDS) continue
                }
                tok in EN_STOPWORDS -> continue
            }
            if (seen.add(tok)) {
                fallbackUnique.add(tok)
            }
        }

        val combined = ArrayList<String>(strongUnique.size + fallbackUnique.size).apply {
            addAll(strongUnique)
            addAll(fallbackUnique)
        }
        val ordered = if (combined.isNotEmpty()) {
            combined.take(48)
        } else if (allTokens.isNotEmpty()) {
            allTokens.distinct().take(16)
        } else {
            emptyList()
        }
        return QueryTerms(orderedTerms = ordered, strongTerms = strongUnique)
    }

    /**
     * Build a safe SQLite FTS4 OR query string with quoted tokens (`"term1" OR "term2"`).
     */
    fun buildFtsQuery(query: String?): String {
        val terms = extractQueryTerms(query).orderedTerms
        if (terms.isEmpty()) return ""
        return terms.filter { it.isNotEmpty() }
            .joinToString(" OR ") { term -> "\"${term.replace("\"", "\"\"")}\"" }
    }

    fun normalizeForDedupe(text: String?): String =
        DEDUPE_STRIP_RE.replace(text.orEmpty().trim(), "").lowercase(Locale.US)

    /**
     * Token-set Jaccard similarity over strong tokens (falling back to all FTS tokens).
     */
    fun jaccardSimilarity(a: String, b: String): Double {
        val normA = normalizeForDedupe(a)
        val normB = normalizeForDedupe(b)
        if (normA.isEmpty() || normB.isEmpty()) return 0.0
        if (normA == normB) return 1.0

        val extA = extractTokens(a)
        val extB = extractTokens(b)
        val setA = (if (extA.strongTokens.isNotEmpty()) extA.strongTokens else extA.allTokens).toSet()
        val setB = (if (extB.strongTokens.isNotEmpty()) extB.strongTokens else extB.allTokens).toSet()
        if (setA.isEmpty() || setB.isEmpty()) return 0.0

        var intersection = 0
        for (tok in setA) {
            if (tok in setB) intersection++
        }
        val union = setA.size + setB.size - intersection
        return if (union <= 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    /**
     * Living-memory temporal decay score in `[0.15, 1.50]`.
     * - Low-importance untouched trivia fades smoothly with age.
     * - High-importance facts and frequently accessed memories retain high floors and receive a recall boost.
     */
    fun computeDecayScore(importance: Double, ageDays: Double, accessCount: Int): Double {
        val imp = importance.coerceIn(0.0, 1.0)
        val days = ageDays.coerceAtLeast(0.0)
        val hits = accessCount.coerceAtLeast(0)

        val tauDays = 14.0 + imp * 90.0 + ln(1.0 + hits) * 35.0
        val floor = (0.15 + 0.55 * imp + min(0.25, ln(1.0 + hits) * 0.10)).coerceAtMost(0.92)
        val boost = min(0.35, ln(1.0 + hits) * 0.12)

        val decayed = floor + (1.0 - floor) * exp(-days / tauDays)
        val reinforced = decayed + boost * exp(-days / (tauDays * 2.0))
        return reinforced.coerceIn(0.15, 1.50)
    }

    /**
     * Pure-Kotlin recall candidate scorer combining strong-token overlap, tag/length density,
     * recency, importance, and living-memory `decayScore`.
     */
    fun scoreRecallCandidate(
        query: String,
        content: String,
        tags: List<String> = emptyList(),
        importance: Double = 0.5,
        decayScore: Double = 1.0,
        referenceTimeMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        val (queryTerms, strongTerms) = extractQueryTerms(query)
        if (queryTerms.isEmpty()) return 0.0

        val contentTokens = extractTokens(content).allTokens.toSet()
        val tagTokens = if (tags.isNotEmpty()) {
            extractTokens(tags.joinToString(" ")).allTokens.toSet()
        } else {
            emptySet()
        }
        val docTokens = if (tagTokens.isEmpty()) contentTokens else (contentTokens + tagTokens)
        if (docTokens.isEmpty()) return 0.0

        val strongHits = strongTerms.count { it in docTokens }
        val allHits = queryTerms.count { it in docTokens }
        val tagHits = if (tagTokens.isEmpty()) 0 else queryTerms.count { it in tagTokens }

        // Drop weak stray single-character matches when query contains concrete multi-char terms.
        if (strongTerms.isNotEmpty() && strongHits == 0 && allHits <= 1) return 0.0
        if (allHits == 0) return 0.0

        val overlapRatio = if (strongTerms.isNotEmpty()) {
            0.75 * (strongHits.toDouble() / strongTerms.size.toDouble()) +
                0.25 * (allHits.toDouble() / queryTerms.size.coerceAtLeast(1).toDouble())
        } else {
            allHits.toDouble() / queryTerms.size.coerceAtLeast(1).toDouble()
        }

        val docNormLen = docTokens.size.coerceAtLeast(4).toDouble()
        val density = (allHits.toDouble() + 0.4 * tagHits.toDouble()) / (docNormLen / 6.0 + 1.0)
        val densityNorm = density / (density + 1.2)

        val ageDays = if (referenceTimeMs > 0L) {
            ((nowMs - referenceTimeMs).coerceAtLeast(0L)).toDouble() / 86_400_000.0
        } else {
            15.0
        }
        val recency = 0.15 + 0.85 * exp(-ageDays / 30.0)
        val imp = importance.coerceIn(0.0, 1.0)
        val decayMult = decayScore.coerceIn(0.2, 1.5)

        val textRel = 0.60 * overlapRatio + 0.40 * densityNorm
        return textRel * (0.60 + 0.20 * recency + 0.20 * imp) * decayMult
    }
}
