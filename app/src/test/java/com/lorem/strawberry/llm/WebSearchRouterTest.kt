package com.lorem.strawberry.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchRouterTest {

    @Test
    fun disabledSettingNeverTriggersSearch() {
        assertFalse(WebSearchRouter.shouldUseWebSearch("What's the weather in Tokyo today?", userSettingEnabled = false))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Latest Android 16 news", userSettingEnabled = false))
    }

    @Test
    fun trivialAndConversationalPromptsSkipSearch() {
        assertFalse(WebSearchRouter.shouldUseWebSearch("Say pong", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Hello", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Thanks!", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("What should I do next?", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Summarize in 2 sentences", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Give me a concrete example", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Tell me a joke about cats", userSettingEnabled = true))
        assertFalse(WebSearchRouter.shouldUseWebSearch("Clean up this voice note into bullets", userSettingEnabled = true))
    }

    @Test
    fun freshnessAndLookupPromptsTriggerSearch() {
        assertTrue(WebSearchRouter.shouldUseWebSearch("What's the weather in Kuala Lumpur today?", userSettingEnabled = true))
        assertTrue(WebSearchRouter.shouldUseWebSearch("Latest Pixel 10 news", userSettingEnabled = true))
        assertTrue(WebSearchRouter.shouldUseWebSearch("Bitcoin price right now", userSettingEnabled = true))
        assertTrue(WebSearchRouter.shouldUseWebSearch("Search online for best ramen near me", userSettingEnabled = true))
        assertTrue(WebSearchRouter.shouldUseWebSearch("Who won the NBA game last night?", userSettingEnabled = true))
        assertTrue(WebSearchRouter.shouldUseWebSearch("Which Android phones support UWB in Europe?", userSettingEnabled = true))
    }
}
