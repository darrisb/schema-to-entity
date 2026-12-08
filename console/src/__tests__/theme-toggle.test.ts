import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../test-support/dom.js";
import {
  THEME_STORAGE_KEY,
  applyTheme,
  currentTheme,
  initTheme,
  mountThemeToggle,
} from "../theme-toggle.js";

installDom();

/** Clears any saved choice so each test starts from the system preference. */
function resetStorage(): void {
  window.localStorage.removeItem(THEME_STORAGE_KEY);
}

/** Sets html data-theme back so one test cannot leak into the next. */
function resetTheme(): void {
  document.documentElement.removeAttribute("data-theme");
}

test("initTheme follows the system preference when nothing is saved", () => {
  resetStorage();
  resetTheme();
  // happy-dom reports no dark preference, so the system theme is light.
  assert.equal(initTheme(), "light");
  assert.equal(document.documentElement.getAttribute("data-theme"), "light");
});

test("the toggle switches data-theme on the next click and back", () => {
  resetStorage();
  resetTheme();
  const container = document.createElement("div");
  const button = mountThemeToggle(container);

  assert.equal(document.documentElement.getAttribute("data-theme"), "light");
  // The button labels the theme it switches to, not the current one.
  assert.equal(button.getAttribute("label"), "Dark mode");

  button.dispatchEvent(new Event("click"));
  assert.equal(document.documentElement.getAttribute("data-theme"), "dark");
  assert.equal(button.getAttribute("label"), "Light mode");

  button.dispatchEvent(new Event("click"));
  assert.equal(document.documentElement.getAttribute("data-theme"), "light");
});

test("the toggle stores the choice in localStorage", () => {
  resetStorage();
  resetTheme();
  const container = document.createElement("div");
  const button = mountThemeToggle(container);

  button.dispatchEvent(new Event("click"));
  assert.equal(window.localStorage.getItem(THEME_STORAGE_KEY), "dark");
});

test("a saved choice is applied on start instead of the system preference", () => {
  resetTheme();
  window.localStorage.setItem(THEME_STORAGE_KEY, "dark");
  assert.equal(initTheme(), "dark");
  assert.equal(document.documentElement.getAttribute("data-theme"), "dark");

  const container = document.createElement("div");
  const button = mountThemeToggle(container);
  assert.equal(document.documentElement.getAttribute("data-theme"), "dark");
  assert.equal(button.getAttribute("label"), "Light mode");
});

test("a junk saved value falls back to the system preference", () => {
  resetTheme();
  window.localStorage.setItem(THEME_STORAGE_KEY, "hot-pink");
  assert.equal(initTheme(), "light");
});

test("storage errors are ignored on read and on write", () => {
  resetTheme();
  const descriptor = Object.getOwnPropertyDescriptor(window, "localStorage");
  const throwing = {
    getItem(): string | null {
      throw new Error("storage blocked");
    },
    setItem(): void {
      throw new Error("storage blocked");
    },
    removeItem(): void {
      throw new Error("storage blocked");
    },
  };
  Object.defineProperty(window, "localStorage", {
    value: throwing,
    configurable: true,
  });
  try {
    const container = document.createElement("div");
    const button = mountThemeToggle(container);
    // No throw: the unreadable store means "no saved choice" (system light),
    // and clicking still switches the theme even though saving fails.
    assert.equal(document.documentElement.getAttribute("data-theme"), "light");
    button.dispatchEvent(new Event("click"));
    assert.equal(document.documentElement.getAttribute("data-theme"), "dark");
    assert.equal(currentTheme(), "dark");
  } finally {
    if (descriptor) {
      Object.defineProperty(window, "localStorage", descriptor);
    }
  }
  resetTheme();
  applyTheme("light");
  assert.equal(document.documentElement.getAttribute("data-theme"), "light");
});
