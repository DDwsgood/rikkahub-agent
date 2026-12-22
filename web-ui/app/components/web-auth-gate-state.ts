export interface WebAuthGateState {
  open: boolean;
  password: string;
  submitting: boolean;
  error: string | null;
}

export type WebAuthGateAction =
  | { type: "auth_required" }
  | { type: "password_changed"; password: string }
  | { type: "submit_started" }
  | { type: "submit_failed"; error: string }
  | { type: "submit_succeeded" };

export const initialWebAuthGateState: WebAuthGateState = {
  open: false,
  password: "",
  submitting: false,
  error: null,
};

/**
 * The gate opens once per auth challenge. Repeated `web-auth-required` signals while it is
 * already open (e.g. multiple concurrent 401 responses) must not clear what the user is
 * typing or the error/submitting state from their current attempt.
 */
export function webAuthGateReducer(
  state: WebAuthGateState,
  action: WebAuthGateAction,
): WebAuthGateState {
  switch (action.type) {
    case "auth_required":
      if (state.open) return state;
      return { open: true, password: "", submitting: false, error: null };
    case "password_changed":
      return { ...state, password: action.password };
    case "submit_started":
      return { ...state, submitting: true, error: null };
    case "submit_failed":
      return { ...state, submitting: false, error: action.error };
    case "submit_succeeded":
      return { open: false, password: "", submitting: false, error: null };
  }
}
