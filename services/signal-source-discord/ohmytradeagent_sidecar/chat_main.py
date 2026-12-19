"""Entrypoint for the /options-chat Discord mirror (PLAN-2026-08-12 Phase 2).

Runs as a SEPARATE Deployment from the SAME image as the trading sidecar, via a `command:` override
in infra/k8s/62-discord-chat-mirror.yaml. Display-only: no Temporal, no tenant/strategy scope, no
trading path. An OOM or crash here can make the mirror stale; it can never drop a trading signal.

ONE browser, ONE TAB PER CHANNEL (``DISCORD_OPTIONS_CHAT_CHANNEL_URLS``). Each channel has its own
watcher, rebuild budget and heartbeat file; the pod heartbeat is touched only while all of them are
alive. Adding a channel is one more URL in that list (plus the BFF allow-list entry).

TWO DIFFERENCES FROM ``main.py`` THAT ARE DELIBERATE:

* **The session file is read from a DIFFERENT path than STATE_DIR.** The operator chose to share one
  Discord account, so there is exactly one ``storage_state.json`` and this pod mounts the trading
  sidecar's PVC READ-ONLY. ``STATE_DIR`` therefore stays a writable emptyDir owning the heartbeat,
  and ``CHAT_STORAGE_STATE_PATH`` points at the read-only mount. Never mkdir the latter.
* **The watcher IS the process.** ``main.py`` isolates its best-effort watchers behind
  ``_log_if_failed`` because the signal watcher must survive them. Here there is nothing to protect:
  if the watcher gives up, exit non-zero so Kubernetes restarts the pod.
"""

from __future__ import annotations

import asyncio
import contextlib
import os
import pathlib
import re
import sys
import time

from dotenv import load_dotenv
from playwright.async_api import async_playwright

from .chat_watcher import ChatWatcher, install_observer
from .media_fetcher import MediaFetcher
from .options_chat_ingest import OptionsChatIngestClient
from .runtime import required, setup_logging

# Only these are blocked. NEVER block xhr/fetch/websocket/script/stylesheet — Discord's gateway is a
# WebSocket and the entire UI is JS; blocking those renders an empty page.
_BLOCKED_RESOURCE_TYPES = {"media", "font"}


def _channel_id_from_url(url: str) -> str:
    """``https://discord.com/channels/<guild>/<channel>`` → channel id.

    Fail fast on anything else: the BFF rejects a mismatched ``channel_id`` for the WHOLE batch, so
    a mis-set URL would otherwise 400 forever with no local signal.
    """
    parts = [p for p in url.strip().rstrip("/").split("/") if p]
    # Must be .../channels/<guild>/<channel>. Matching on "ends in digits" alone would happily
    # accept a GUILD url and return the guild id as the channel — which 400s every batch forever.
    try:
        idx = parts.index("channels")
    except ValueError:
        raise SystemExit(
            f"DISCORD_OPTIONS_CHAT_CHANNEL_URL is not a channel URL: {url!r}"
        ) from None
    tail = parts[idx + 1 :]
    if len(tail) != 2 or not all(seg.isdigit() for seg in tail):
        raise SystemExit(f"DISCORD_OPTIONS_CHAT_CHANNEL_URL is not a channel URL: {url!r}")
    return tail[1]


def _channel_urls() -> list[str]:
    """The channels to mirror, one tab each in ONE browser.

    ``DISCORD_OPTIONS_CHAT_CHANNEL_URLS`` is a comma- or whitespace-separated list; when it is unset
    the single ``DISCORD_OPTIONS_CHAT_CHANNEL_URL`` is used. Every entry is validated here so a bad
    one fails the boot, and a channel listed twice is refused.
    """
    raw = os.getenv("DISCORD_OPTIONS_CHAT_CHANNEL_URLS", "").strip()
    urls = (
        [u for u in re.split(r"[,\s]+", raw) if u]
        if raw
        else [required("DISCORD_OPTIONS_CHAT_CHANNEL_URL")]
    )
    ids = [_channel_id_from_url(u) for u in urls]
    if len(set(ids)) != len(ids):
        raise SystemExit(f"DISCORD_OPTIONS_CHAT_CHANNEL_URLS lists a channel twice: {ids}")
    return urls


def _all_fresh(paths: list[pathlib.Path], *, now: float, max_age_secs: float) -> bool:
    """True when every per-channel heartbeat exists and was touched within ``max_age_secs``."""
    try:
        return all(now - p.stat().st_mtime <= max_age_secs for p in paths)
    except FileNotFoundError:
        return False


# A channel heartbeat older than this means that tab is stuck. The watcher touches it every loop
# (~12s) and before each rebuild backoff; the slowest healthy gap is the capped 60s rebuild backoff
# followed by one 45s tab load.
_CHANNEL_HEARTBEAT_MAX_AGE_SECS = 150.0
_POD_HEARTBEAT_INTERVAL_SECS = 10.0


async def _pod_heartbeat(pod_heartbeat: pathlib.Path, channel_heartbeats: list[pathlib.Path]) -> None:
    """Touch the pod heartbeat (the liveness probe's file) only while EVERY tab is alive.

    With one shared file a healthy tab would keep the probe green while another sat blind.
    """
    while True:
        if _all_fresh(
            channel_heartbeats, now=time.time(), max_age_secs=_CHANNEL_HEARTBEAT_MAX_AGE_SECS
        ):
            pod_heartbeat.touch()
        await asyncio.sleep(_POD_HEARTBEAT_INTERVAL_SECS)


async def _run_after(delay_secs: float, watcher: ChatWatcher, context) -> None:
    if delay_secs > 0:
        await asyncio.sleep(delay_secs)
    await watcher.run_on_context(context)


async def _run() -> int:
    load_dotenv()
    log = setup_logging(os.getenv("LOG_LEVEL", "INFO"), "options_chat_mirror")

    channel_urls = _channel_urls()
    channel_ids = [_channel_id_from_url(u) for u in channel_urls]
    bff_url = required("BFF_INTERNAL_URL")
    ingest_token = required("OPTIONS_CHAT_INGEST_TOKEN")

    # Writable: owns the heartbeat the liveness probe reads.
    state_dir = pathlib.Path(os.getenv("STATE_DIR", "/app/state"))
    state_dir.mkdir(parents=True, exist_ok=True)
    heartbeat_path = state_dir / "heartbeat"

    # READ-ONLY mount — deliberately never mkdir'd. Playwright only reads it (a single
    # async_readfile at context creation), so a read-only bind mount is enough.
    storage_state = pathlib.Path(
        os.getenv("CHAT_STORAGE_STATE_PATH", "/app/session/storage_state.json")
    )
    if not storage_state.exists():
        raise SystemExit(f"{storage_state} missing — is the session PVC mounted?")

    # A node reboot restarts both Discord pods at once; the shared account must not reconnect in
    # lockstep from one IP. The initContainer supplies the stagger, this is the in-process backstop
    # for a crashloop (initContainers do not re-run on container restart).
    startup_delay = float(os.getenv("CHAT_STARTUP_DELAY_SECS", "0") or 0)
    if startup_delay > 0:
        log.info("staggering startup by %.0fs before opening a Discord session", startup_delay)
        await asyncio.sleep(startup_delay)

    # The tabs share one Discord account; open them one at a time, not in lockstep.
    tab_stagger = float(os.getenv("CHAT_TAB_STAGGER_SECS", "30") or 0)

    ingest = OptionsChatIngestClient(base_url=bff_url, token=ingest_token, log=log)
    media = MediaFetcher(base_url=bff_url, token=ingest_token, log=log)
    # One watcher, one tab and one heartbeat file per channel. The child logger puts the channel
    # id on every line, so "alive" and "crashed" say which tab they mean.
    watchers = [
        ChatWatcher(
            channel_url=url,
            channel_id=cid,
            ingest=ingest,
            heartbeat_path=state_dir / f"heartbeat-{cid}",
            log=log.getChild(cid),
        )
        for url, cid in zip(channel_urls, channel_ids, strict=True)
    ]
    channel_heartbeats = [state_dir / f"heartbeat-{cid}" for cid in channel_ids]

    log.info("options-chat mirror starting channels=%s bff=%s", ",".join(channel_ids), bff_url)
    try:
        async with async_playwright() as pw:
            browser = await pw.chromium.launch(
                headless=True,
                args=[
                    "--disable-dev-shm-usage",
                    "--disable-gpu",
                    # We read attachment URLs out of the DOM and never need pixels, so Blink is told
                    # not to fetch or decode images at all. This is the single largest memory saving
                    # — and the reason _pick_source_url must prefer the anchor over the <img>, since
                    # the img left behind is Discord's placeholder.
                    "--blink-settings=imagesEnabled=false",
                    # 384, matching the proven trading sidecar. Lowering to 256 would trade pod
                    # memory for renderer crashes, and a crash burns this pod's rebuild budget.
                    "--js-flags=--max-old-space-size=384",
                ],
            )
            context = await browser.new_context(storage_state=str(storage_state))
            # blink-settings already covers images; routing them too would add an IPC round-trip per
            # request for no gain. media/font are not covered by it.
            await context.route(
                "**/*",
                lambda route: route.abort("blockedbyclient")
                if route.request.resource_type in _BLOCKED_RESOURCE_TYPES
                else route.continue_(),
            )
            await install_observer(context, watchers)
            # ISOLATION: media fetching is best-effort and MUST NOT delay or kill the message
            # mirror. Run it as a sibling with a log-only done-callback — the same shape main.py
            # uses to keep its best-effort watchers away from the trading-critical signal watcher.
            media_task = asyncio.create_task(media.run(), name="media-fetcher")
            media_task.add_done_callback(
                lambda t: log.error("media fetcher exited: %r", t.exception())
                if not t.cancelled() and t.exception()
                else None
            )
            heartbeat_task = asyncio.create_task(
                _pod_heartbeat(heartbeat_path, channel_heartbeats), name="pod-heartbeat"
            )
            watcher_tasks = [
                asyncio.create_task(_run_after(i * tab_stagger, w, context), name=f"chat-{cid}")
                for i, (w, cid) in enumerate(zip(watchers, channel_ids, strict=True))
            ]
            try:
                # A watcher returns only when its tab could not be rebuilt. One giving up ends the
                # process so Kubernetes restarts the pod with every tab fresh.
                done, _ = await asyncio.wait(watcher_tasks, return_when=asyncio.FIRST_COMPLETED)
                for t in done:
                    t.result()  # surface an unexpected exception instead of swallowing it
            finally:
                for t in (*watcher_tasks, heartbeat_task):
                    t.cancel()
                for t in (*watcher_tasks, heartbeat_task):
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await t
                # cancel() only REQUESTS cancellation; without awaiting, the fetcher could still be
                # mid-request while the browser closes underneath it. Await the cancellation so
                # shutdown is ordered.
                media_task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await media_task
            await browser.close()
    finally:
        await ingest.aclose()
        await media.aclose()

    # run_on_context only returns when a tab could not be rebuilt.
    log.error("options-chat watcher gave up — exiting so Kubernetes restarts the pod")
    return 1


def main() -> None:
    sys.exit(asyncio.run(_run()))


if __name__ == "__main__":
    main()
