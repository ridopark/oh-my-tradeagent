"""Entrypoint wiring for the /options-chat mirror.

Small surface, but two of these guard mistakes that fail only in production: a mis-set channel URL
would 400 every batch forever at the BFF, and importing this module must not drag in temporalio.
"""

from __future__ import annotations

import subprocess
import sys

import pytest

from ohmytradeagent_sidecar.chat_main import _all_fresh, _channel_id_from_url, _channel_urls


def test_channel_id_is_taken_from_the_url():
    assert (
        _channel_id_from_url("https://discord.com/channels/769790224921395200/786109983065505792")
        == "786109983065505792"
    )
    assert (
        _channel_id_from_url("https://discord.com/channels/769790224921395200/786109983065505792/")
        == "786109983065505792"
    )


@pytest.mark.parametrize(
    "bad",
    [
        "https://discord.com/channels/769790224921395200",  # no channel segment
        "https://discord.com/channels/guild/channel",  # non-numeric
        "not-a-url",
        "",
    ],
)
def test_a_malformed_channel_url_fails_fast_at_boot(bad):
    # The BFF rejects a mismatched channel_id for the WHOLE batch, so a bad URL would otherwise
    # 400 forever with no local signal. Crash at startup instead.
    with pytest.raises(SystemExit):
        _channel_id_from_url(bad)


def test_the_chat_entrypoint_does_not_import_temporalio():
    """This pod never dials Temporal. Importing `main` (or `.emitter`) would pull tens of MB of
    Temporal SDK into a memory-budgeted Chromium pod for nothing."""
    code = (
        "import sys; import ohmytradeagent_sidecar.chat_main; "
        "print('temporalio' in sys.modules)"
    )
    out = subprocess.run(
        [sys.executable, "-c", code], capture_output=True, text=True, check=True
    )
    assert out.stdout.strip() == "False"


# ---- several channels in one browser (one tab each) ----

CHAT = "https://discord.com/channels/769790224921395200/786109983065505792"
SIGNALS = "https://discord.com/channels/769790224921395200/769797179992571914"
LOTTO = "https://discord.com/channels/769790224921395200/880503518878892143"


def test_channel_urls_reads_the_list(monkeypatch):
    monkeypatch.setenv("DISCORD_OPTIONS_CHAT_CHANNEL_URLS", f"{CHAT}, {SIGNALS}\n{LOTTO}")
    monkeypatch.setenv("DISCORD_OPTIONS_CHAT_CHANNEL_URL", "https://ignored.example/")
    assert _channel_urls() == [CHAT, SIGNALS, LOTTO]


def test_channel_urls_falls_back_to_the_single_url(monkeypatch):
    monkeypatch.delenv("DISCORD_OPTIONS_CHAT_CHANNEL_URLS", raising=False)
    monkeypatch.setenv("DISCORD_OPTIONS_CHAT_CHANNEL_URL", CHAT)
    assert _channel_urls() == [CHAT]


def test_channel_urls_rejects_a_channel_listed_twice(monkeypatch):
    # Two tabs on one channel would double every ingest and double the Discord load for nothing.
    monkeypatch.setenv("DISCORD_OPTIONS_CHAT_CHANNEL_URLS", f"{CHAT},{CHAT}/")
    with pytest.raises(SystemExit):
        _channel_urls()


def test_channel_urls_rejects_a_malformed_entry(monkeypatch):
    monkeypatch.setenv(
        "DISCORD_OPTIONS_CHAT_CHANNEL_URLS",
        f"{CHAT},https://discord.com/channels/769790224921395200",
    )
    with pytest.raises(SystemExit):
        _channel_urls()


def test_all_fresh_needs_every_channel_heartbeat(tmp_path):
    # The pod heartbeat is only touched while EVERY tab is alive, so one blind tab cannot hide
    # behind the others (the 2026-07-01 renderer crash was masked by a shared heartbeat).
    a, b = tmp_path / "heartbeat-1", tmp_path / "heartbeat-2"
    a.touch()
    now = a.stat().st_mtime
    assert not _all_fresh([a, b], now=now, max_age_secs=100)  # b was never written
    b.touch()
    assert _all_fresh([a, b], now=now + 50, max_age_secs=100)
    assert not _all_fresh([a, b], now=now + 500, max_age_secs=100)  # both stale
