package com.lorem.strawberry.llm

/**
 * Lightweight intent heuristic so enabling "Live Web Search" does not pay `:online` search
 * latency and token overhead on trivial conversational, creative, or utility turns
 * (e.g. "Say pong", "Summarize in 2 sentences", "Tell me a joke").
 */
object WebSearchRouter {

    private val FRESHNESS_OR_LOOKUP_REGEX = Regex(
        pattern = "\\b(" +
            "today|tonight|yesterday|tomorrow|right now|currently|latest|recent|recently|" +
            "news|headline|headlines|breaking|weather|forecast|temperature|rain|storm|" +
            "score|scores|standings|match|game|won|win|winner|schedule|fixture|" +
            "price|prices|stock|stocks|crypto|bitcoin|btc|eth|usd|eur|myr|exchange rate|market|" +
            "release|released|launch|announced|update|version|changelog|patch notes|" +
            "near me|nearby|open now|hours|address|directions|traffic|flight|flights|" +
            "search|look up|lookup|google|check online|find online|web|website|url|link|source|sources|" +
            "who is the current|who leads|president|prime minister|ceo|elected|election|" +
            "2025|2026|2027|2028" +
            ")\\b",
        option = RegexOption.IGNORE_CASE
    )

    private val LOCAL_OR_CREATIVE_PREFIX_REGEX = Regex(
        pattern = "^(" +
            "say |repeat |echo |ping\\b|hi\\b|hello\\b|hey\\b|thanks\\b|thank you|" +
            "ok\\b|okay\\b|cool\\b|nice\\b|got it|never mind|stop\\b|" +
            "summarize|summary|tldr|tl;dr|rewrite|rephrase|proofread|fix grammar|translate|" +
            "explain|give me a concrete example|what should i do next|brainstorm|" +
            "write a |draft a |compose a |create a |make a |tell me a joke|poem|story|" +
            "clean up|turn this into|convert |calculate |solve " +
            ")",
        option = RegexOption.IGNORE_CASE
    )

    private val FACTUAL_QUESTION_REGEX = Regex(
        pattern = "\\b(who|what|when|where|which|how much|how many|is there|are there|does .+ have|best .+ for)\\b",
        option = RegexOption.IGNORE_CASE
    )

    /**
     * Returns true only when [userSettingEnabled] is on AND [query] likely benefits from
     * live web search rather than pure model knowledge or conversational context.
     */
    fun shouldUseWebSearch(query: String, userSettingEnabled: Boolean): Boolean {
        if (!userSettingEnabled) return false
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return false

        // Explicit freshness, real-time, price, weather, news, or search cues always trigger web search.
        if (FRESHNESS_OR_LOOKUP_REGEX.containsMatchIn(trimmed)) return true

        // Short acknowledgements / utility / creative / follow-up requests stay fast without web search.
        if (LOCAL_OR_CREATIVE_PREFIX_REGEX.containsMatchIn(trimmed)) return false
        if (trimmed.length <= 24 && !trimmed.contains("?")) return false

        // Longer external factual questions (e.g. "Which Android phones support ...") still use web search.
        return trimmed.length >= 28 && FACTUAL_QUESTION_REGEX.containsMatchIn(trimmed)
    }
}
