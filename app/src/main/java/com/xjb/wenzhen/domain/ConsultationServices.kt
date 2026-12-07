package com.xjb.wenzhen.domain

import com.xjb.wenzhen.data.api.LlmClient
import com.xjb.wenzhen.data.cases.CaseJsonCodec
import com.xjb.wenzhen.data.model.CaseGenerationDepartments
import com.xjb.wenzhen.data.model.ChatMessage
import com.xjb.wenzhen.data.model.ClinicalRequestType
import com.xjb.wenzhen.data.model.Difficulty
import com.xjb.wenzhen.data.model.LlmConfig
import com.xjb.wenzhen.data.model.LlmMessage
import com.xjb.wenzhen.data.model.MedicalCase
import com.xjb.wenzhen.data.model.MessageRole
import com.xjb.wenzhen.data.model.MessageDeliveryState
import com.xjb.wenzhen.data.model.PatientPersonality
import com.xjb.wenzhen.data.model.EncounterType
import kotlinx.coroutines.CancellationException

class PatientChatService(
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
) {
    suspend fun reply(
        config: LlmConfig,
        medicalCase: MedicalCase,
        messages: List<ChatMessage>,
        personality: PatientPersonality = PatientPersonality.COOPERATIVE,
        encounterType: EncounterType = EncounterType.OUTPATIENT,
    ): String {
        val apiMessages = buildPatientMessages(medicalCase, messages, personality, encounterType)
        return llmClient.complete(
            config = config,
            messages = apiMessages,
            jsonMode = false,
            temperature = 0.8,
        ).trim()
    }

    suspend fun replyStreaming(
        config: LlmConfig,
        medicalCase: MedicalCase,
        messages: List<ChatMessage>,
        personality: PatientPersonality = PatientPersonality.COOPERATIVE,
        encounterType: EncounterType = EncounterType.OUTPATIENT,
        onDelta: suspend (String) -> Unit,
    ): String {
        return llmClient.stream(
            config = config,
            messages = buildPatientMessages(medicalCase, messages, personality, encounterType),
            temperature = 0.8,
            onDelta = onDelta,
        ).trim()
    }

    private fun buildPatientMessages(
        medicalCase: MedicalCase,
        messages: List<ChatMessage>,
        personality: PatientPersonality,
        encounterType: EncounterType,
    ): List<LlmMessage> = buildList {
        add(LlmMessage("system", promptBuilder.buildPatientPrompt(medicalCase, personality, encounterType)))
        // 本轮医生提问在 AppViewModel.sendMessage 里被标记为 SENDING，回复完成后才改成 SENT。
        // 若这里只保留 SENT，API 收到的最后一条会是「上一轮患者回复」，模型就会回答上一轮问题
        // （用户反馈的「答非所问 / 滞后一轮」）。因此把「医生且 SENDING」一并纳入，
        // 保证请求体末尾始终是当前这一轮的医生提问。FAILED 不纳入，避免把未送达的问题当上下文。
        val usable = messages.filter { message ->
            message.role != MessageRole.SYSTEM &&
                (message.deliveryState == MessageDeliveryState.SENT ||
                    (message.role == MessageRole.DOCTOR && message.deliveryState == MessageDeliveryState.SENDING))
        }
        val context = if (usable.size <= 80) usable else listOf(usable.first()) + usable.takeLast(79)
        context.forEach { message ->
            add(
                LlmMessage(
                    role = if (message.role == MessageRole.DOCTOR) "user" else "assistant",
                    content = message.content,
                )
            )
        }
    }
}

class ClinicalDataService(
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
) {
    suspend fun request(
        config: LlmConfig,
        medicalCase: MedicalCase,
        requestType: ClinicalRequestType,
        item: String,
    ): String {
        return llmClient.complete(
            config = config,
            messages = listOf(
                LlmMessage(
                    "system",
                    promptBuilder.buildClinicalResultPrompt(medicalCase, requestType, item),
                ),
                LlmMessage("user", "请给出“${item}”的${requestType.label}结果。"),
            ),
            jsonMode = false,
            temperature = 0.2,
        ).trim()
    }
}

class MedicalRecordService(
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
) {
    suspend fun generate(
        config: LlmConfig,
        medicalCase: MedicalCase,
        messages: List<ChatMessage>,
        initialDiagnosis: String,
        diagnosisBasis: String,
        encounterType: EncounterType = EncounterType.INPATIENT,
        treatmentAnswer: String = "",
    ): String {
        val raw = llmClient.complete(
            config = config,
            messages = listOf(
                LlmMessage("system", promptBuilder.buildRecordSystemPrompt(medicalCase, encounterType)),
                LlmMessage(
                    "user",
                    promptBuilder.buildRecordUserPrompt(
                        messages = messages,
                        initialDiagnosis = initialDiagnosis,
                        diagnosisBasis = diagnosisBasis,
                        encounterType = encounterType,
                        treatmentAnswer = treatmentAnswer,
                    ),
                ),
            ),
            jsonMode = false,
            temperature = 0.2,
        )
        return RecordParser.parse(raw, initialDiagnosis, encounterType, treatmentAnswer)
    }
}

class ScoreService(
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
) {
    suspend fun evaluate(
        config: LlmConfig,
        medicalCase: MedicalCase,
        messages: List<ChatMessage>,
        initialDiagnosis: String,
        diagnosisBasis: String,
        encounterType: EncounterType = EncounterType.OUTPATIENT,
        treatmentAnswer: String = "",
    ): ScoreResult {
        // 分数只由本地规则决定，而且不依赖网络：先算规则分，LLM 只补充文字点评。
        // 这样 LLM 超时、限流或返回损坏 JSON 时，仍然能拿到分数并写入历史。
        val rule = RuleScoreCalculator.compute(
            medicalCase = medicalCase,
            messages = messages,
            initialDiagnosis = initialDiagnosis,
            diagnosisBasis = diagnosisBasis,
            treatmentAnswer = treatmentAnswer,
        )
        val parsed = try {
            val raw = llmClient.complete(
                config = config,
                messages = listOf(
                    LlmMessage("system", promptBuilder.buildScoreSystemPrompt(medicalCase, encounterType)),
                    LlmMessage(
                        "user",
                        promptBuilder.buildScoreUserPrompt(messages, initialDiagnosis, diagnosisBasis, treatmentAnswer, encounterType),
                    ),
                ),
                jsonMode = true,
                temperature = 0.2,
            )
            ScoreParser.parse(raw)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return ruleOnly(medicalCase, messages, rule, error)
        }
        val reconciled = ScoreReconciler.reconcile(parsed, medicalCase, messages, rule)
        return reconciled.copy(
            correctDiagnosis = medicalCase.correctDiagnosis,
            aiCommentStatus = AiCommentStatus.OK,
            aiCommentError = null,
        )
    }

    companion object {
        /**
         * 只有规则分、没有 AI 点评的结果：分项、覆盖要点和证据链与正常结果一致，
         * 优点/改进建议/诊断解析留空，并标记 [AiCommentStatus.FAILED]，结果页据此提供“重新生成 AI 点评”。
         */
        fun ruleOnly(
            medicalCase: MedicalCase,
            messages: List<ChatMessage>,
            rule: RuleScore,
            error: Throwable? = null,
        ): ScoreResult {
            val empty = ScoreResult(
                totalScore = 0,
                coverageScore = 0,
                techniqueScore = 0,
                communicationScore = 0,
                diagnosisScore = 0,
                coveredPoints = emptyList(),
                missedQuestions = emptyList(),
                strengths = emptyList(),
                improvements = emptyList(),
                correctDiagnosis = medicalCase.correctDiagnosis,
                diagnosisExplanation = "",
            )
            return ScoreReconciler.reconcile(empty, medicalCase, messages, rule).copy(
                aiCommentStatus = AiCommentStatus.FAILED,
                aiCommentError = error?.message?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

object ScoreReconciler {
    fun reconcile(
        score: ScoreResult,
        medicalCase: MedicalCase,
        messages: List<ChatMessage>,
        rule: RuleScore = RuleScoreCalculator.compute(
            medicalCase = medicalCase,
            messages = messages,
            initialDiagnosis = "",
        ),
    ): ScoreResult {
        val coveredPoints = rule.evidence
            .filter { it.messageIndexes.isNotEmpty() }
            .map { item ->
                val refs = item.messageIndexes.joinToString("") { "[$it]" }
                "${item.question}（见$refs）"
            }
            .distinct()
        return score.copy(
            coverageScore = rule.coverage,
            techniqueScore = rule.technique,
            communicationScore = rule.communication,
            diagnosisScore = rule.diagnosis,
            treatmentScore = rule.treatment,
            totalScore = rule.total,
            coveredPoints = coveredPoints,
            missedQuestions = rule.missedQuestions.distinct(),
            improvements = (score.improvements + rule.notes).distinct(),
            evidence = rule.evidence,
            diagnosisClues = rule.diagnosisClues,
            isLegacy = false,
        )
    }
}

class CaseGenerationService(
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
) {
    suspend fun generate(
        config: LlmConfig,
        department: String,
        difficulty: Difficulty,
        personality: PatientPersonality = PatientPersonality.COOPERATIVE,
        encounterType: EncounterType = EncounterType.OUTPATIENT,
    ): Pair<MedicalCase, PatientPersonality> {
        val raw = llmClient.complete(
            config = config,
            messages = listOf(
                LlmMessage(
                    "system",
                    promptBuilder.buildCaseGenerationPrompt(
                        department = department,
                        difficulty = difficulty,
                        personality = personality,
                        encounterType = encounterType,
                        departmentHint = CaseGenerationDepartments.hintFor(department),
                    ),
                ),
                LlmMessage("user", "请按要求生成这个$department、${difficulty.label}难度、${encounterType.label}的教学病例，只输出 JSON。"),
            ),
            jsonMode = true,
            temperature = 0.9,
        )
        val medicalCase = CaseJsonCodec.parseGenerated(raw, department, difficulty)
        val finalPersonality = if (personality.availableFor(medicalCase.patient.age)) {
            personality
        } else {
            PatientPersonality.COOPERATIVE
        }
        return medicalCase to finalPersonality
    }
}
