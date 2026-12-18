package com.example.jarvis

class JarvisEngine(
    private val answerLookup: (String) -> String,
    private val maxTurns: Int = 10
) {
    data class Turn(
        val userMessage: String,
        val assistantMessage: String,
        val topic: String
    )

    private val turns = ArrayDeque<Turn>()

    init {
        require(maxTurns > 0) { "Conversation memory must keep at least one turn." }
    }

    @Synchronized
    fun respond(message: String): String {
        val question = message.trim()
        if (question.isEmpty()) return ""

        val previousTurn = turns.lastOrNull()
        val followUpTurn = previousTurn?.takeIf { isContextualFollowUp(question) }
        val topic = when {
            followUpTurn != null -> followUpTurn.topic
            previousTurn != null && RECALL_PATTERN.matches(question) -> previousTurn.topic
            else -> extractTopic(question)
        }
        val response = when {
            RECALL_PATTERN.matches(question) -> recallRecentConversation()
            followUpTurn != null -> respondWithContext(question, followUpTurn, topic)
            else -> answerLookup(question)
        }

        rememberTurn(question, response, topic)
        return response
    }

    @Synchronized
    fun recentTurns(): List<Turn> = turns.toList()

    @Synchronized
    fun rememberResponse(userMessage: String, assistantMessage: String) {
        val question = userMessage.trim()
        val response = assistantMessage.trim()
        if (question.isEmpty() || response.isEmpty()) return

        val topic = turns.lastOrNull()
            ?.takeIf { isContextualFollowUp(question) }
            ?.topic
            ?: extractTopic(question)
        rememberTurn(question, response, topic)
    }

    private fun rememberTurn(question: String, response: String, topic: String) {
        turns.addLast(Turn(question, response, topic))
        while (turns.size > maxTurns) turns.removeFirst()
    }

    private fun recallRecentConversation(): String {
        if (turns.isEmpty()) return "We haven't had a conversation yet."
        return turns.toList()
            .takeLast(RECALL_TURN_COUNT)
            .joinToString(separator = " ") { turn ->
                "You asked: ${turn.userMessage}. I replied: ${turn.assistantMessage}"
            }
    }

    private fun respondWithContext(question: String, previousTurn: Turn, topic: String): String {
        val normalized = question.lowercase().trimEnd('?', '.', '!')
        return when {
            normalized in REPEAT_PHRASES ->
                "Sure. ${previousTurn.assistantMessage}"
            ELABORATION_PHRASES.any { normalized.startsWith(it) } ->
                "We were discussing $topic. ${previousTurn.assistantMessage} " +
                    "I don't have additional detail on that topic in the offline library yet."
            else ->
                "By that, I understand you mean $topic. ${previousTurn.assistantMessage}"
        }
    }

    private fun extractTopic(message: String): String {
        val topic = message.trim()
            .replace(QUESTION_PREFIX, "")
            .trim()
            .trimEnd('?', '.', '!')
        return topic.ifBlank { message.trim() }
    }

    private fun isContextualFollowUp(message: String): Boolean {
        val normalized = message.lowercase().trim().trimEnd('?', '.', '!')
        return normalized in REPEAT_PHRASES ||
            ELABORATION_PHRASES.any { normalized.startsWith(it) } ||
            normalized in SHORT_FOLLOW_UPS ||
            CONTEXT_REFERENCE_REGEX.containsMatchIn(normalized)
    }

    companion object {
        private const val RECALL_TURN_COUNT = 3
        private val QUESTION_PREFIX = Regex(
            "^(what is|what's|who is|tell me about|explain)\\s+",
            RegexOption.IGNORE_CASE
        )
        private val RECALL_PATTERN = Regex(
            "^(what were we talking about|what was my last question|what did i ask earlier)[?.!]*$",
            RegexOption.IGNORE_CASE
        )
        private val CONTEXT_REFERENCE_REGEX = Regex(
            "\\b(it|that|this|they|them|those|these)\\b",
            RegexOption.IGNORE_CASE
        )
        private val REPEAT_PHRASES = setOf(
            "repeat that",
            "say that again",
            "what did you say"
        )
        private val ELABORATION_PHRASES = setOf(
            "tell me more",
            "explain more",
            "can you elaborate",
            "elaborate"
        )
        private val SHORT_FOLLOW_UPS = setOf("why", "how so", "what do you mean")
    }
}
