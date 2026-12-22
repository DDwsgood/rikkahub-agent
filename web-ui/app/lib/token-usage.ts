import type { TokenUsage } from "~/types";

/** Total usage of every model request behind a message. */
export function accumulateUsage(usage: TokenUsage): TokenUsage {
  const promptTokens = usage.promptTokens + (usage.priorPromptTokens ?? 0);
  const completionTokens = usage.completionTokens + (usage.priorCompletionTokens ?? 0);
  return {
    promptTokens,
    completionTokens,
    cachedTokens: usage.cachedTokens + (usage.priorCachedTokens ?? 0),
    totalTokens: promptTokens + completionTokens,
  };
}
