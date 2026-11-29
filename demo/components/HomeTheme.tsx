"use client";

const KEY = "home-theme";

/** Runs before the page paints, so a visitor who chose a theme never sees the other one flash. */
export const THEME_BOOT = `try{var t=localStorage.getItem("${KEY}");if(t==="dark"||t==="light")document.currentScript.parentElement.dataset.theme=t}catch(e){}`;

/**
 * The light/dark button in the home page's top bar. With no choice made the page follows the
 * visitor's system setting (home.css); a click sets data-theme on .home and remembers it in this
 * browser. Which label shows is decided by the stylesheet, so there is no state here.
 */
export function HomeTheme() {
  function flip() {
    const root = document.querySelector<HTMLElement>(".home");
    if (!root) return;
    const dark = root.dataset.theme ? root.dataset.theme === "dark" : window.matchMedia("(prefers-color-scheme: dark)").matches;
    const next = dark ? "light" : "dark";
    root.dataset.theme = next;
    try {
      localStorage.setItem(KEY, next);
    } catch {
      // Storage is blocked: the choice lasts for this visit only.
    }
  }
  return (
    <button type="button" className="theme" onClick={flip} aria-label="Switch between light and dark">
      <span className="to-dark">Dark</span>
      <span className="to-light">Light</span>
    </button>
  );
}
