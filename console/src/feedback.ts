/**
 * CV-002: injectable user feedback for the console screens.
 *
 * Screens replace window.confirm with the library's modal ui-dialog
 * (confirmDialog) and answer every successful write with a short
 * success-toned ui-toaster toast (showToast). Both reach a screen through
 * one ScreenFeedback parameter so tests can inject fakes: the DOM suites
 * must not depend on a live modal or real dismiss timers, and the library
 * cannot be imported at module top level under node --test — its component
 * classes extend HTMLElement when the module evaluates, before a test's
 * installDom() has run. The defaults therefore reach the library through a
 * dynamic import, which in the browser resolves from the module cache
 * main.ts already filled. Errors never travel here: every screen keeps
 * showing them in its own inline error area.
 */

import type { ConfirmDialogOptions, ToastTone } from "@visual-ui/components";

/** Ask a yes/no question through a ui-dialog; resolves true when confirmed. */
export type ConfirmDialog = (options: ConfirmDialogOptions) => Promise<boolean>;

/** Toast a short success confirmation through the shared ui-toaster. */
export type Notify = (message: string, tone?: ToastTone) => void;

/** The two ways a screen talks back to the user after an action. */
export interface ScreenFeedback {
  confirm: ConfirmDialog;
  notify: Notify;
}

/** The real feedback: ui-dialog confirmations and success-toned toasts. */
export const screenFeedback: ScreenFeedback = {
  confirm: (options) =>
    import("@visual-ui/components").then((ui) => ui.confirmDialog(options)),
  notify: (message, tone = "success") => {
    void import("@visual-ui/components").then((ui) => {
      ui.showToast(message, { tone });
    });
  },
};
