"""One observer binding shared by several channel tabs in one browser context."""

from __future__ import annotations

import asyncio
import logging

from ohmytradeagent_sidecar.chat_watcher import BINDING_NAME, ChatWatcher, install_observer


class _FakeContext:
    def __init__(self) -> None:
        self.bindings: dict[str, object] = {}
        self.init_scripts: list[str] = []

    async def expose_binding(self, name, callback) -> None:
        if name in self.bindings:
            raise RuntimeError(f"{name} already registered")
        self.bindings[name] = callback

    async def add_init_script(self, script) -> None:
        self.init_scripts.append(script)


def _watcher(tmp_path, channel_id: str) -> ChatWatcher:
    return ChatWatcher(
        channel_url=f"https://discord.com/channels/1/{channel_id}",
        channel_id=channel_id,
        ingest=None,  # never reached: these tests do not sweep
        heartbeat_path=tmp_path / f"heartbeat-{channel_id}",
        log=logging.getLogger("test"),
    )


def _woken(w: ChatWatcher) -> bool:
    return w._wake.is_set()


def test_one_binding_serves_every_watcher(tmp_path):
    ctx = _FakeContext()
    watchers = [_watcher(tmp_path, "11"), _watcher(tmp_path, "22")]
    asyncio.run(install_observer(ctx, watchers))
    # Registered once: a second expose_binding on the same context raises in Playwright.
    assert list(ctx.bindings) == [BINDING_NAME]
    assert len(ctx.init_scripts) == 1


def test_a_mutation_wakes_only_the_tab_it_happened_in(tmp_path):
    ctx = _FakeContext()
    a, b = _watcher(tmp_path, "11"), _watcher(tmp_path, "22")
    page_a, page_b = object(), object()
    a._page, b._page = page_a, page_b

    async def go() -> None:
        await install_observer(ctx, [a, b])
        await ctx.bindings[BINDING_NAME]({"page": page_b}, "m")

    asyncio.run(go())
    assert not _woken(a)
    assert _woken(b)


def test_a_mutation_from_an_unknown_page_wakes_everyone(tmp_path):
    # A tab mid-rebuild is not yet recorded as anyone's; a spare sweep is cheap, a missed one is
    # a message that waits for the 10s safety net.
    ctx = _FakeContext()
    a, b = _watcher(tmp_path, "11"), _watcher(tmp_path, "22")

    async def go() -> None:
        await install_observer(ctx, [a, b])
        await ctx.bindings[BINDING_NAME]({"page": object()}, "m")

    asyncio.run(go())
    assert _woken(a) and _woken(b)


def test_the_binding_never_raises(tmp_path):
    # A raise inside a Playwright binding is invisible on the Python side.
    ctx = _FakeContext()
    a = _watcher(tmp_path, "11")

    async def go() -> None:
        await install_observer(ctx, [a])
        await ctx.bindings[BINDING_NAME](None, "m")

    asyncio.run(go())
    assert _woken(a)
