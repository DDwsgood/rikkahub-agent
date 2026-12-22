import * as React from "react";
import { useTranslation } from "react-i18next";

import { extractErrorMessage } from "~/lib/error";
import { onWebAuthRequired, requestWebAuthToken } from "~/services/api";
import { Button } from "~/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "~/components/ui/card";
import { Input } from "~/components/ui/input";
import {
  initialWebAuthGateState,
  webAuthGateReducer,
} from "./web-auth-gate-state";

export function WebAuthGate() {
  const { t } = useTranslation();
  const [state, dispatch] = React.useReducer(webAuthGateReducer, initialWebAuthGateState);
  const inputRef = React.useRef<HTMLInputElement | null>(null);
  const { open, password, submitting, error } = state;

  React.useEffect(() => {
    return onWebAuthRequired(() => {
      dispatch({ type: "auth_required" });
    });
  }, []);

  React.useEffect(() => {
    if (!open) return;
    inputRef.current?.focus();
  }, [open]);

  const onSubmit = React.useCallback(
    async (event: React.FormEvent<HTMLFormElement>) => {
      event.preventDefault();
      if (password.length === 0) {
        dispatch({ type: "submit_failed", error: t("web_auth_gate.password_required") });
        return;
      }

      dispatch({ type: "submit_started" });
      try {
        await requestWebAuthToken(password);
        dispatch({ type: "submit_succeeded" });
        window.location.reload();
      } catch (submitError) {
        dispatch({
          type: "submit_failed",
          error: extractErrorMessage(submitError, t("web_auth_gate.unlock_failed")),
        });
      }
    },
    [password, t],
  );

  if (!open) return null;

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-[2px]">
      <Card className="w-full max-w-sm">
        <CardHeader>
          <CardTitle>{t("web_auth_gate.title")}</CardTitle>
          <CardDescription>{t("web_auth_gate.description")}</CardDescription>
        </CardHeader>
        <CardContent>
          <form className="space-y-3" onSubmit={onSubmit}>
            <Input
              ref={inputRef}
              type="password"
              value={password}
              onChange={(event) => {
                dispatch({ type: "password_changed", password: event.target.value });
              }}
              placeholder={t("web_auth_gate.password_placeholder")}
              autoComplete="current-password"
              disabled={submitting}
            />
            {error ? <p className="text-sm text-destructive">{error}</p> : null}
            <Button className="w-full" type="submit" disabled={submitting}>
              {submitting ? t("web_auth_gate.unlocking") : t("web_auth_gate.unlock")}
            </Button>
          </form>
        </CardContent>
      </Card>
    </div>
  );
}
