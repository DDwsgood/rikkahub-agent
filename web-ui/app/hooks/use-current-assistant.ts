import * as React from "react";

import { useSettingsStore } from "~/stores";
import type { AssistantProfile, Settings } from "~/types";

/** Pinned Main Bot assistant id (mirrors DEFAULT_ASSISTANT_ID on the server). */
export const MAIN_BOT_ASSISTANT_ID = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e";

export interface UseCurrentAssistantResult {
  settings: Settings | null;
  assistants: AssistantProfile[];
  currentAssistantId: string | null;
  currentAssistant: AssistantProfile | null;
}

export function useCurrentAssistant(): UseCurrentAssistantResult {
  const settings = useSettingsStore((state) => state.settings);

  const assistants = React.useMemo(() => {
    const all = settings?.assistants ?? [];
    // Single-Bot mode: never expose legacy assistants or follow the drifting assistantId.
    return all.filter((assistant) => assistant.id === MAIN_BOT_ASSISTANT_ID);
  }, [settings?.assistants]);

  const currentAssistant = assistants[0] ?? null;
  const currentAssistantId = currentAssistant?.id ?? null;

  return {
    settings,
    assistants,
    currentAssistantId,
    currentAssistant,
  };
}
