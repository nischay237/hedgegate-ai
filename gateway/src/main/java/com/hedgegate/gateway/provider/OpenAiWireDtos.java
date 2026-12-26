package com.hedgegate.gateway.provider;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Wire DTOs for OpenAI-compatible Chat Completions APIs
 * (OpenAI, Groq, Together, OpenRouter, vLLM, Ollama /v1, LiteLLM, etc.).
 */
public final class OpenAiWireDtos {

    private OpenAiWireDtos() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChatCompletionRequest(
            String model,
            List<ChatMessage> messages,
            Double temperature,
            @JsonProperty("max_tokens") Integer maxTokens
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatMessage(
            String role,
            String content
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatCompletionResponse(
            String id,
            String model,
            List<Choice> choices,
            Usage usage
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Choice(
            Integer index,
            ChatMessage message,
            String text,
            @JsonProperty("finish_reason") String finishReason
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Usage(
            @JsonProperty("prompt_tokens") Integer promptTokens,
            @JsonProperty("completion_tokens") Integer completionTokens,
            @JsonProperty("total_tokens") Integer totalTokens
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ErrorEnvelope(
            ErrorDetail error,
            String message
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ErrorDetail(
            String message,
            String type,
            String code
    ) {}
}
