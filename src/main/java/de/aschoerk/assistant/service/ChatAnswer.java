package de.aschoerk.assistant.service;

import java.math.BigDecimal;

/**
 * One model answer together with its token usage and the estimated price.
 * {@code costUsd} is {@code null} when the provider does not publish pricing
 * (e.g. a local Ollama server), {@code promptTokens}/{@code completionTokens}
 * can be {@code null} when the provider does not report usage.
 */
public record ChatAnswer(String content,
                         String model,
                         Integer promptTokens,
                         Integer completionTokens,
                         BigDecimal costUsd) {
}
