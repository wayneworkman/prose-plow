package us.theworkmans.proseplow.core.chat

import us.theworkmans.proseplow.core.engine.ContextBudget
import us.theworkmans.proseplow.core.engine.GenerationRequest
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.model.SamplingParams
import us.theworkmans.proseplow.core.prompt.PromptMessage
import us.theworkmans.proseplow.core.prompt.PromptRole
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.tools.QwenToolFormat

/**
 * What a session sends to the model.
 *
 * @property messages the conversation, reduced by the history rules of [promptHistory].
 * @property continueFinalMessage true when the last of [messages] is the partial answer that the
 *   model is to continue (see [ChatSession.forContinuation]).
 */
data class PromptHistory(val messages: List<PromptMessage>, val continueFinalMessage: Boolean)

/**
 * The conversation as the model is to see it. The rules:
 *
 * - Every user message is sent, in order, also one whose reply failed. That can put two user
 *   messages in a row, which every bundled model's format accepts.
 * - An assistant message is sent only if it has an answer: a reply that failed, was stopped or
 *   ended before it produced any text is left out entirely. So is the empty placeholder of the
 *   reply that is about to be generated.
 * - Text is trimmed of surrounding whitespace, by the definition the models' templates use
 *   ([PromptWhitespace]). That is what each model's reference code does before encoding, and it
 *   makes the stored text and the rendered text agree for every model.
 * - A reply that is streaming and already has text is being continued: it is sent last, with only
 *   its start trimmed, because the model carries on from its exact end.
 *
 * The system prompt is not part of this: it is a setting of the model, added to the request.
 *
 * @param exactText true for a model that continues text
 *   ([us.theworkmans.proseplow.core.model.ModelFamily.continuesText]). The same messages are
 *   sent, but nothing is trimmed from any of them: such a model writes on from the very
 *   characters it is given, and a space at the end of them decides what comes next.
 * @param includeTools true when the receiving model understands tool calls and tool results
 *   ([ModelSpec.supportsTools]). When false, tool results are omitted and `<tool_call>` blocks
 *   are stripped from earlier assistant replies so that a model without tool training sees only
 *   the conversation's prose.
 */
fun ChatSession.promptHistory(exactText: Boolean = false, includeTools: Boolean = true): PromptHistory {
    val last = messages.lastOrNull()
    val continued = last?.takeIf {
        it.role == Role.ASSISTANT && it.status == MessageStatus.STREAMING && !PromptWhitespace.isBlank(it.text)
    }
    val sent = ArrayList<PromptMessage>(messages.size)
    for (message in messages) {
        when (message.role) {
            Role.USER -> sent += PromptMessage(PromptRole.USER, if (exactText) message.text else PromptWhitespace.strip(message.text))
            Role.TOOL -> if (includeTools) {
                val content = if (exactText) message.text else PromptWhitespace.strip(message.text)
                sent += PromptMessage(PromptRole.TOOL, QwenToolFormat.sanitizeToolResponse(content))
            }
            Role.ASSISTANT -> when {
                message === continued ->
                    sent += PromptMessage(PromptRole.ASSISTANT, if (exactText) message.text else PromptWhitespace.stripStart(message.text))
                message.status == MessageStatus.STREAMING -> Unit
                else -> {
                    val content = when {
                        exactText -> message.text
                        includeTools -> PromptWhitespace.strip(message.text)
                        else -> QwenToolFormat.stripToolCalls(message.text)
                    }
                    if (!PromptWhitespace.isBlank(content)) {
                        sent += PromptMessage(PromptRole.ASSISTANT, content)
                    }
                }
            }
        }
    }
    return PromptHistory(sent, continueFinalMessage = continued != null)
}

/**
 * The request for the reply this session is waiting for. It is addressed to the model the
 * streaming reply was stamped with, so the engine refuses it if another model has been loaded
 * since; without a streaming reply it is addressed to the session's current model.
 *
 * @param model the model that is to write the reply. Its family decides whether the messages
 *   are sent trimmed, as a chat model's own template would have them, or exactly as they are
 *   (see [promptHistory]). It is asked for, rather than left to a default, so that no caller can
 *   send a model that continues text a prompt with its last space missing.
 * @param systemPrompt the system prompt the settings hold for that model, or null.
 * @param extraSystemText further system text describing enabled tools for [model], or null.
 * @param maxContextTokens the size the settings hold as the most that model's context may grow
 *   to, or null to leave that to the engine.
 */
fun ChatSession.generationRequest(
    model: ModelSpec,
    systemPrompt: String?,
    sampling: SamplingParams? = null,
    maxNewTokens: Int? = null,
    maxContextTokens: Int? = null,
    extraSystemText: String? = null,
): GenerationRequest {
    val history = promptHistory(exactText = model.family.continuesText, includeTools = model.supportsTools)
    return GenerationRequest(
        modelId = messages.lastOrNull { it.status == MessageStatus.STREAMING }?.modelId ?: modelId,
        messages = history.messages,
        systemPrompt = systemPrompt,
        extraSystemText = if (model.supportsTools) extraSystemText else null,
        continueFinalMessage = history.continueFinalMessage,
        sampling = sampling,
        maxNewTokens = maxNewTokens,
        maxContextTokens = maxContextTokens,
    )
}

/**
 * Builds a [GenerationRequest] for a background wakeup turn from staged [messages] and the model's
 * captured settings, without requiring an unlocked [ChatSession].
 */
fun wakeupGenerationRequest(
    model: ModelSpec,
    messages: List<PromptMessage>,
    systemPrompt: String?,
    sampling: SamplingParams? = null,
    maxNewTokens: Int? = null,
    maxContextTokens: Int? = null,
    extraSystemText: String? = null,
): GenerationRequest = GenerationRequest(
    modelId = model.id,
    messages = messages,
    systemPrompt = systemPrompt,
    extraSystemText = if (model.supportsTools) extraSystemText else null,
    continueFinalMessage = false,
    sampling = sampling,
    maxNewTokens = maxNewTokens,
    maxContextTokens = maxContextTokens,
)

/**
 * Selects the newest whole user turns of [messages] (cutting strictly at [ContextBudget.startCandidates]
 * user-message boundaries so tool responses and assistant steps are never orphaned) that fit within
 * [maxChars] total characters and [maxMessages] entries, for staging recent chat context into a
 * Keystore-sealed wakeup job bundle.
 */
fun stageRecentPromptMessages(
    messages: List<PromptMessage>,
    maxChars: Int,
    maxMessages: Int = 64,
): List<PromptMessage> {
    if (messages.isEmpty() || maxChars <= 0 || maxMessages <= 0) return emptyList()
    val starts = ContextBudget.startCandidates(messages)
    for (start in starts) {
        val count = messages.size - start
        if (count > maxMessages) continue
        var chars = 0
        for (index in start until messages.size) {
            chars += messages[index].content.length
            if (chars > maxChars) break
        }
        if (chars <= maxChars) {
            return messages.subList(start, messages.size).toList()
        }
    }
    return emptyList()
}
