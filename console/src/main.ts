import { ComponentRegistry } from "@visual-ui/core";
import {
  installNeutralTheme,
  registerNativeComponents,
} from "@visual-ui/components";
import { mountThemeToggle } from "./theme-toggle.js";
import { start } from "./router.js";

// Define ui-card, ui-text, ui-button, ui-dropdown, ui-input and ui-table
// before the first render so the placeholder screens are upgraded.
registerNativeComponents(new ComponentRegistry());

// CV-001: the black-and-white theme tokens, then the saved/system theme,
// both before the first render so nothing paints in the wrong colours.
installNeutralTheme();

const header = document.getElementById("header-actions");
if (header instanceof HTMLElement) {
  mountThemeToggle(header);
}

const app = document.getElementById("app");
if (app) {
  start(app);
}
