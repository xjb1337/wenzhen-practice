package com.xjb.wenzhen.domain

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

class ScoreParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class ScoreEvidence(
    val question: String,
    val messageIndexes: List<Int>,
)

/**
 * AI 点评（优点、改进建议、诊断解析）是否生成成功。分数始终来自本地规则分，
 * 点评失败只影响文字反馈，不影响分数和入库。旧记录没有该字段，按 OK 解析。
 */
enum class AiCommentStatus {
    OK,
    FAILED;

    companion object {
        fun from(value: String?): AiCommentStatus =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: OK
    }
}

data class ScoreResult(
    val totalScore: Int,
    val coverageScore: Int,
    val techniqueScore: Int,
    val communicationScore: Int,
    val diagnosisScore: Int,
    val coveredPoints: List<String>,
    val missedQuestions: List<String>,
    val strengths: List<String>,
    val improvements: List<String>,
    val correctDiagnosis: String,
    val diagnosisExplanation: String,
    val treatmentScore: Int = 0,
    val isLegacy: Boolean = false,
    val evidence: List<ScoreEvidence> = emptyList(),
    val aiCommentStatus: AiCommentStatus = AiCommentStatus.OK,
    /** 本次 AI 点评失败的原因，只用于当次界面提示，不写入 scoreJson。 */
    val aiCommentError: String? = null,
    val diagnosisClues: List<DiagnosisClue> = emptyList(),
) {
    val aiCommentFailed: Boolean get() = aiCommentStatus == AiCommentStatus.FAILED

    val coverageMax: Int get() = if (isLegacy) 40 else 35
    val techniqueMax: Int get() = if (isLegacy) 20 else 15
    val communicationMax: Int get() = if (isLegacy) 20 else 15

    val gradeLabel: String
        get() = when {
            totalScore >= 90 -> "优秀"
            totalScore >= 80 -> "良好"
            totalScore >= 70 -> "合格"
            totalScore >= 60 -> "有待提高"
            else -> "需要加强"
        }
}

object ScoreParser {
    private val listSplitPattern = Regex("[\\n；;、]")

    fun parse(raw: String): ScoreResult = parse(raw, requireBreakdown = false)

    /** 统计页轻量快速路径：只提取 missedQuestions，跳过分项/证据/点评等无关字段。 */
    fun extractMissedQuestions(raw: String): List<String> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith('{')) {
            return try {
                parse(raw).missedQuestions
            } catch (_: ScoreParseException) {
                emptyList()
            }
        }
        return try {
            val json = JSONObject(trimmed)
            readStringList(json, "missedQuestions", "missedPoints", "遗漏问题", "遗漏要点")
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 读取历史评分时沿用存档总分。缺失的分项不补成 0 分。 */
    fun parseStored(raw: String, savedTotal: Int): ScoreResult? = try {
        parse(raw, requireBreakdown = true).copy(totalScore = savedTotal)
    } catch (_: ScoreParseException) {
        null
    }

    private fun parse(raw: String, requireBreakdown: Boolean): ScoreResult {
        val json = extractJsonObject(raw)
        val breakdown = json.optJSONObject("breakdown")
            ?: json.optJSONObject("分项")
            ?: json

        val coverage = findScore(
            breakdown,
            "questioningCoverage", "coverage", "问诊要点覆盖", "问诊要点覆盖分数",
        ) ?: findScore(json, "问诊要点覆盖分数")
        val technique = findScore(
            breakdown,
            "techniqueAndOrder", "technique", "问诊技巧与顺序", "问诊技巧与顺序分数",
        ) ?: findScore(json, "问诊技巧与顺序分数")
        val communication = findScore(
            breakdown,
            "communication", "医患沟通", "医患沟通分数",
        ) ?: findScore(json, "医患沟通分数")
        val diagnosis = findScore(
            breakdown,
            "diagnosisAccuracy", "diagnosis", "诊断准确", "诊断准确分数",
        ) ?: findScore(json, "诊断准确分数")
        val treatment = findScore(
            breakdown, "treatment", "treatmentPlan", "治疗", "治疗方案", "治疗评分",
        ) ?: findScore(json, "治疗评分")

        if (requireBreakdown && listOf(coverage, technique, communication, diagnosis).any { it == null }) {
            throw ScoreParseException("历史记录缺少完整评分分项。")
        }
        val explicitTotal = findScore(json, "totalScore", "total", "总分")
        if (explicitTotal == null && listOf(coverage, technique, communication, diagnosis, treatment).all { it == null }) {
            throw ScoreParseException("评分 JSON 缺少总分和分项分数，请重试。")
        }

        // v1.1 及以前的记录没有治疗分项，沿用旧满分 40/20/20/20，避免历史分数被截断。
        val legacy = treatment == null
        val coverageValue = (coverage ?: 0).coerceIn(0, if (legacy) 40 else 35)
        val techniqueValue = (technique ?: 0).coerceIn(0, if (legacy) 20 else 15)
        val communicationValue = (communication ?: 0).coerceIn(0, if (legacy) 20 else 15)
        val diagnosisValue = (diagnosis ?: 0).coerceIn(0, 20)
        val treatmentValue = (treatment ?: 0).coerceIn(0, 15)
        val computedTotal = coverageValue + techniqueValue + communicationValue + diagnosisValue + treatmentValue
        // 总分以经过上下限裁剪后的分项相加为准，避免模型返回的 totalScore 与分项不一致。
        val total = computedTotal.coerceIn(0, 100)

        return ScoreResult(
            totalScore = total,
            coverageScore = coverageValue,
            techniqueScore = techniqueValue,
            communicationScore = communicationValue,
            diagnosisScore = diagnosisValue,
            coveredPoints = readStringList(json, "coveredPoints", "coveredKeyPoints", "已覆盖要点"),
            missedQuestions = readStringList(
                json,
                "missedQuestions", "missedPoints", "遗漏问题", "遗漏要点",
            ),
            strengths = readStringList(json, "strengths", "优点"),
            improvements = readStringList(json, "improvements", "suggestions", "改进建议"),
            correctDiagnosis = readText(json, "correctDiagnosis", "正确诊断"),
            diagnosisExplanation = readText(
                json,
                "diagnosisExplanation", "correctDiagnosisExplanation", "diagnosisAnalysis",
                "正确诊断解析", "诊断解析",
            ),
            treatmentScore = treatmentValue,
            isLegacy = legacy,
            evidence = readEvidence(json),
            diagnosisClues = if (requireBreakdown) readDiagnosisClues(json.optJSONArray("diagnosisClues")) else emptyList(),
            aiCommentStatus = AiCommentStatus.from(json.optString("aiCommentStatus")),
        )
    }

    fun encode(score: ScoreResult): String = JSONObject().apply {
        put("totalScore", score.totalScore)
        put("breakdown", JSONObject().apply {
            put("questioningCoverage", score.coverageScore)
            put("techniqueAndOrder", score.techniqueScore)
            put("communication", score.communicationScore)
            put("diagnosisAccuracy", score.diagnosisScore)
            if (!score.isLegacy) put("treatment", score.treatmentScore)
        })
        put("coveredPoints", JSONArray(score.coveredPoints))
        put("missedQuestions", JSONArray(score.missedQuestions))
        put("strengths", JSONArray(score.strengths))
        put("improvements", JSONArray(score.improvements))
        put("correctDiagnosis", score.correctDiagnosis)
        put("diagnosisExplanation", score.diagnosisExplanation)
        put("aiCommentStatus", score.aiCommentStatus.name)
        if (score.diagnosisClues.isNotEmpty()) {
            put("diagnosisClues", JSONArray().apply {
                score.diagnosisClues.forEach { clue ->
                    put(JSONObject().put("text", clue.text).put("messageNumber", clue.messageNumber))
                }
            })
        }
        put("questionEvidence", JSONArray().apply {
            score.evidence.forEach { item ->
                put(JSONObject().apply {
                    put("question", item.question)
                    put("messageIndexes", JSONArray(item.messageIndexes))
                })
            }
        })
    }.toString()

    private fun readDiagnosisClues(array: JSONArray?): List<DiagnosisClue> {
        if (array == null) return emptyList()
        return (0 until array.length()).asSequence().mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val text = item.optString("text").trim()
            val number = item.optInt("messageNumber", -1)
            if (text.isBlank() || number <= 0) null else DiagnosisClue(text, number)
        }.distinct().take(2).toList()
    }

    private fun readEvidence(json: JSONObject): List<ScoreEvidence> {
        val array = json.optJSONArray("questionEvidence")
            ?: json.optJSONArray("evidence")
            ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val question = item.optString("question").trim()
                if (question.isEmpty()) continue
                val indexes = item.optJSONArray("messageIndexes")
                val values = buildList {
                    if (indexes != null) {
                        for (i in 0 until indexes.length()) {
                            val value = indexes.optInt(i, -1)
                            if (value > 0) add(value)
                        }
                    }
                }.distinct().sorted()
                add(ScoreEvidence(question = question, messageIndexes = values))
            }
        }
    }

    private fun extractJsonObject(raw: String): JSONObject {
        val cleaned = raw.lineSequence()
            .filterNot { it.trim().startsWith("```") }
            .joinToString("\n")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw ScoreParseException("未能从 AI 回复中解析出评分 JSON，请重试。")
        }
        return try {
            JSONObject(cleaned.substring(start, end + 1))
        } catch (error: Exception) {
            throw ScoreParseException("评分 JSON 格式损坏，请重试。", error)
        }
    }

    private fun findScore(json: JSONObject, vararg keys: String): Int? {
        keys.forEach { key ->
            if (!json.has(key) || json.isNull(key)) return@forEach
            val value = json.opt(key)
            val parsed = when (value) {
                is Number -> value.toDouble()
                is String -> value.trim().removeSuffix("分").toDoubleOrNull()
                else -> null
            }
            if (parsed != null && !parsed.isNaN()) return parsed.roundToInt()
        }
        return null
    }

    private fun readText(json: JSONObject, vararg keys: String): String {
        keys.forEach { key ->
            val value = json.opt(key)
            if (value != null && value != JSONObject.NULL && value !is JSONArray) {
                val text = value.toString().trim()
                if (text.isNotEmpty()) return text
            }
        }
        return ""
    }

    private fun readStringList(json: JSONObject, vararg keys: String): List<String> {
        keys.forEach { key ->
            val value = json.opt(key)
            if (value is JSONArray) {
                return (0 until value.length()).mapNotNull { index ->
                    value.opt(index)?.takeIf { it != JSONObject.NULL }?.toString()?.trim()
                        ?.removePrefix("-")?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
            }
            if (value is String && value.isNotBlank()) {
                return value.split(listSplitPattern)
                    .map { it.trim().removePrefix("-").trim() }
                    .filter { it.isNotEmpty() }
            }
        }
        return emptyList()
    }
}
