package dev.takt.app.ai

/**
 * Multi-provider direct API configuration with **DeepSeek direct API** as the primary default,
 * plus OpenAI, OpenRouter, Anthropic Claude, Google Gemini, and Custom OpenAI-compatible URLs.
 */
enum class AiProvider(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val wireFormat: WireFormat
) {
    DEEPSEEK(
        displayName = "DeepSeek API",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        wireFormat = WireFormat.OPENAI_COMPAT
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        wireFormat = WireFormat.OPENAI_COMPAT
    ),
    OPENROUTER(
        displayName = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "deepseek/deepseek-chat",
        wireFormat = WireFormat.OPENAI_COMPAT
    ),
    CLAUDE(
        displayName = "Anthropic Claude",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-3-5-sonnet-latest",
        wireFormat = WireFormat.ANTHROPIC
    ),
    GEMINI(
        displayName = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
        wireFormat = WireFormat.GEMINI
    ),
    CUSTOM(
        displayName = "Свой Base URL",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        wireFormat = WireFormat.OPENAI_COMPAT
    );

    enum class WireFormat { OPENAI_COMPAT, ANTHROPIC, GEMINI }
}

data class AiProviderConfig(
    val provider: AiProvider = AiProvider.DEEPSEEK,
    val apiKey: String = "",
    val baseUrl: String = AiProvider.DEEPSEEK.defaultBaseUrl,
    val model: String = AiProvider.DEEPSEEK.defaultModel
) {
    val isConfigured: Boolean get() = apiKey.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank()
}
