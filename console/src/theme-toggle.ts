/**
 * CV-001: light/dark switch for the neutral theme.
 *
 * installNeutralTheme() (from @visual-ui/components) reacts to a data-theme
 * attribute on <html>; this module owns that attribute. On load it applies the
 * choice saved in localStorage, falling back to the system preference, and the
 * header button flips between the two themes and remembers the new choice.
 * Storage access is wrapped in try/catch so private-mode or disabled storage
 * never breaks the toggle (or the page).
 */

export type Theme = "light" | "dark";

/** localStorage key holding the user's explicit theme choice. */
export const THEME_STORAGE_KEY = "console-theme";

/** The button offers the theme it would switch to. */
const TOGGLE_LABELS: Record<Theme, string> = {
  light: "Light mode",
  dark: "Dark mode",
};

function isTheme(value: unknown): value is Theme {
  return value === "light" || value === "dark";
}

/** Sets data-theme on <html> so the neutral theme tokens switch. */
export function applyTheme(theme: Theme): void {
  document.documentElement.setAttribute("data-theme", theme);
}

/** Reads the saved choice; a storage error or junk value means "no choice". */
export function readStoredTheme(): Theme | null {
  try {
    const value = window.localStorage.getItem(THEME_STORAGE_KEY);
    return isTheme(value) ? value : null;
  } catch {
    return null;
  }
}

/** Saves the choice; when storage is unavailable the theme still applies. */
export function storeTheme(theme: Theme): void {
  try {
    window.localStorage.setItem(THEME_STORAGE_KEY, theme);
  } catch {
    // Private mode or blocked storage: the choice lives for this page only.
  }
}

/** The theme the system prefers, used until the user picks one explicitly. */
export function systemTheme(): Theme {
  try {
    return window.matchMedia("(prefers-color-scheme: dark)").matches
      ? "dark"
      : "light";
  } catch {
    return "light";
  }
}

/** Applies the saved choice, or the system preference when there is none. */
export function initTheme(): Theme {
  const theme = readStoredTheme() ?? systemTheme();
  applyTheme(theme);
  return theme;
}

/** The theme currently on <html> ("light" until data-theme says otherwise). */
export function currentTheme(): Theme {
  return document.documentElement.getAttribute("data-theme") === "dark"
    ? "dark"
    : "light";
}

/**
 * Builds the ghost ui-button that switches data-theme on <html>, applies the
 * starting theme, and appends the button to container (the app header).
 */
export function mountThemeToggle(container: HTMLElement): HTMLElement {
  const button = document.createElement("ui-button");
  button.setAttribute("variant", "ghost");

  const setLabels = (theme: Theme): void => {
    const next: Theme = theme === "dark" ? "light" : "dark";
    button.setAttribute("label", TOGGLE_LABELS[next]);
    button.setAttribute("aria-label", `Switch to the ${next} theme`);
  };

  setLabels(initTheme());

  button.addEventListener("click", () => {
    const next: Theme = currentTheme() === "dark" ? "light" : "dark";
    applyTheme(next);
    storeTheme(next);
    setLabels(next);
  });

  container.append(button);
  return button;
}
