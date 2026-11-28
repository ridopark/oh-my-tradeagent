"use client";

import { useEffect } from "react";

const clamp = (v: number) => Math.max(0, Math.min(1, v));

/**
 * The home page's scroll engine. It renders nothing: it writes three things the stylesheet reads.
 *   --y on .home          how far down the whole page is (the progress line in the top bar)
 *   --p on [data-scroll]  0 as the element enters the bottom of the window, 1 once it is well in
 *   data-step on [data-pin], and .on/.done on its notes: which part of the pinned scene is shown
 * Without it (scripts off) or with reduced motion on, the stylesheet's defaults show everything.
 */
export function HomeMotion() {
  useEffect(() => {
    const root = document.querySelector<HTMLElement>(".home");
    if (!root || window.matchMedia("(prefers-reduced-motion: reduce)").matches) return;
    const scrolls = Array.from(root.querySelectorAll<HTMLElement>("[data-scroll]"));
    const pins = Array.from(root.querySelectorAll<HTMLElement>("[data-pin]"));

    let queued = false;
    function update() {
      queued = false;
      const vh = window.innerHeight;
      // The pinned scene needs room for a drawing beside its notes.
      const motion = window.innerWidth >= 1000 && vh >= 620;
      root!.classList.toggle("motion", motion);
      const total = document.documentElement.scrollHeight - vh;
      root!.style.setProperty("--y", clamp(window.scrollY / Math.max(1, total)).toFixed(4));
      for (const el of scrolls) {
        const r = el.getBoundingClientRect();
        if (r.bottom < -vh || r.top > vh * 2) continue;
        const span = Number(el.dataset.scroll) || 0.85;
        el.style.setProperty("--p", clamp((vh * 0.95 - r.top) / (vh * span)).toFixed(4));
      }
      for (const pin of pins) {
        if (!motion) {
          pin.removeAttribute("data-step");
          continue;
        }
        const n = Number(pin.dataset.pin);
        const r = pin.getBoundingClientRect();
        const sp = clamp(-r.top / Math.max(1, r.height - vh));
        const step = Math.min(n, Math.floor(sp * n) + 1);
        if (pin.dataset.step === String(step)) continue;
        pin.dataset.step = String(step);
        pin.querySelectorAll<HTMLElement>("[data-n]").forEach((el) => {
          const i = Number(el.dataset.n);
          el.classList.toggle("on", i === step);
          el.classList.toggle("done", i < step);
        });
      }
    }
    function onScroll() {
      if (queued) return;
      queued = true;
      requestAnimationFrame(update);
    }
    update();
    window.addEventListener("scroll", onScroll, { passive: true });
    window.addEventListener("resize", onScroll);
    return () => {
      window.removeEventListener("scroll", onScroll);
      window.removeEventListener("resize", onScroll);
    };
  }, []);
  return null;
}
