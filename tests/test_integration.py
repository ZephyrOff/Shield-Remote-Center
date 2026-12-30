"""The integration in a real Home Assistant, against a fake Shield."""

from __future__ import annotations

import asyncio
from pathlib import Path
import shutil
import socket

from fake_shield import TOKEN, FakeShield
import pytest

from homeassistant import bootstrap
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import entity_registry as er
from homeassistant.runner import RuntimeConfig

ROOT = Path(__file__).parent.parent
DOMAIN = "shield_remote_center"


class FakeRemote:
    """Stands for the Android TV remote protocol, which needs a real TV."""

    instances: list[FakeRemote] = []

    def __init__(self, **kwargs) -> None:
        self.is_on = True
        self.volume_info = {"level": 5, "max": 20, "muted": False}
        self.sent: list[tuple] = []
        self._available = lambda _: None
        FakeRemote.instances.append(self)

    def add_is_on_updated_callback(self, callback) -> None: ...
    def add_volume_info_updated_callback(self, callback) -> None: ...
    def add_is_available_updated_callback(self, callback) -> None: ...
    async def async_generate_cert_if_missing(self) -> None: ...
    async def async_connect(self) -> None: ...
    def keep_reconnecting(self, callback) -> None: ...
    def disconnect(self) -> None: ...
    async def async_start_pairing(self) -> None: ...
    async def async_finish_pairing(self, code: str) -> None: ...

    def send_key_command(self, key, direction="SHORT") -> None:
        self.sent.append((key, direction))

    def send_text(self, text: str) -> None:
        self.sent.append(("text", text))

    def send_launch_app_command(self, link: str) -> None:
        self.sent.append(("link", link))


async def _wait_for(condition, what: str) -> None:
    for _ in range(100):
        if condition():
            return
        await asyncio.sleep(0.05)
    pytest.fail(f"Timeout waiting for {what}")


async def _start_hass(config: Path) -> HomeAssistant:
    shutil.copytree(
        ROOT / "custom_components",
        config / "custom_components",
        ignore=shutil.ignore_patterns("__pycache__"),
    )
    with socket.socket() as free:
        free.bind(("127.0.0.1", 0))
        port = free.getsockname()[1]
    (config / "configuration.yaml").write_text(
        f"http:\n  server_port: {port}\n  server_host: 127.0.0.1\n"
    )
    hass = await bootstrap.async_setup_hass(
        RuntimeConfig(config_dir=str(config), skip_pip=True)
    )
    assert hass is not None
    await hass.async_start()
    return hass


async def _scenario(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    shield = FakeShield(tmp_path)
    await shield.start()
    config = tmp_path / "config"
    config.mkdir()
    hass = await _start_hass(config)
    try:
        flow = hass.config_entries.flow
        result = await flow.async_init(DOMAIN, context={"source": "user"})
        user = {"host": "127.0.0.1", "port": shield.port, "token": "wrong"}
        result = await flow.async_configure(result["flow_id"], user)
        assert result["errors"] == {"base": "invalid_auth"}
        result = await flow.async_configure(result["flow_id"], user | {"token": TOKEN})
        assert result["type"] == "menu", result

        # The integration is loaded: replace the remote protocol, then pair
        module = __import__(
            f"custom_components.{DOMAIN}.remote_control", fromlist=["AndroidTVRemote"]
        )
        monkeypatch.setattr(module, "AndroidTVRemote", FakeRemote)
        result = await flow.async_configure(result["flow_id"], {"next_step_id": "pair"})
        assert result["step_id"] == "pair", result
        result = await flow.async_configure(result["flow_id"], {"code": "1A2B3C"})
        assert result["type"] == "create_entry", result
        entry = result["result"]
        assert entry.data["fingerprint"] == shield.fingerprint
        await hass.async_block_till_done()

        registry = er.async_get(hass)
        entities = {
            item.unique_id.partition("_")[2] or "media_player": item.entity_id
            for item in er.async_entries_for_config_entry(registry, entry.entry_id)
        }
        player = entities["media_player"]
        remote = entities["remote"]
        target = {"entity_id": player}

        def state():
            return hass.states.get(player)

        await _wait_for(
            lambda: state() and state().attributes.get("source_list") == ["Netflix"],
            "the applications",
        )
        await _wait_for(lambda: hass.states.get(remote).state == "on", "the remote")
        assert state().state == "playing"
        assert state().attributes["media_title"] == "A film"
        assert state().attributes["media_artist"] == "Someone"
        assert state().attributes["app_name"] == "Netflix"
        assert state().attributes["volume_level"] == 0.25
        assert hass.states.get(entities["android"]).state == "11"
        assert hass.states.get(entities["foreground_app"]).state == "Netflix"
        assert hass.states.get(entities["accessibility"]).state == "on"

        async def call(domain: str, service: str, data: dict, **kwargs):
            return await hass.services.async_call(
                domain, service, data, blocking=True, **kwargs
            )

        fake = FakeRemote.instances[-1]
        await call("remote", "send_command", {"entity_id": remote, "command": ["DPAD_UP"], "num_repeats": 2, "delay_secs": 0})
        await call("remote", "send_command", {"entity_id": remote, "command": ["DPAD_CENTER"], "hold_secs": 0.05})
        assert fake.sent == [
            ("DPAD_UP", "SHORT"),
            ("DPAD_UP", "SHORT"),
            ("DPAD_CENTER", "START_LONG"),
            ("DPAD_CENTER", "END_LONG"),
        ]
        fake.sent.clear()
        await call("media_player", "volume_up", target)
        await call("media_player", "volume_mute", target | {"is_volume_muted": True})
        assert fake.sent == [("VOLUME_UP", "SHORT"), ("VOLUME_MUTE", "SHORT")]

        def asked(message_type: str) -> list[dict]:
            return [item for item in shield.requests if item["type"] == message_type]

        await call("media_player", "select_source", target | {"source": "Netflix"})
        assert asked("launch")[-1]["app_id"] == "com.netflix.ninja"

        # Without a focused field, the text goes through the remote protocol
        fake.sent.clear()
        await call(DOMAIN, "send_text", target | {"text": "a"})
        await call(DOMAIN, "delete_text", target)
        assert fake.sent == [("text", "a"), ("DEL", "SHORT")]

        # With a field, its content is replaced; two quick additions don't get lost
        await shield.publish_keyboard()
        await _wait_for(lambda: state().attributes["keyboard_active"], "the field")
        await asyncio.gather(
            call(DOMAIN, "send_text", target | {"text": "g"}),
            call(DOMAIN, "send_text", target | {"text": "e"}),
        )
        assert shield.field_text == "strange"
        await call(DOMAIN, "delete_text", target | {"count": 2})
        assert shield.field_text == "stran"
        await call(DOMAIN, "submit_text", target)
        assert asked("keyboard_submit")

        with pytest.raises(HomeAssistantError, match="maintenance mode"):
            await call(DOMAIN, "adb_shell", target | {"command": "id"}, return_response=True)
        await call("button", "press", {"entity_id": entities["reboot"]})
        assert asked("adb")[-1]["action"] == "reboot"

        # Notifications: the new options, and the events of the app
        events = []
        hass.bus.async_listen(f"{DOMAIN}_event", lambda event: events.append(event.data))
        await call(DOMAIN, "send_popup", target | {"primary": "Who?", "reply": "Name", "queue": True, "sound": True})
        notify = asked("notify")[-1]
        assert (notify["reply"], notify["queue"], notify["sound"]) == ("Name", True, True)
        await call(DOMAIN, "send_toast", target | {"primary": "Hi", "position": "bottom_left"})
        assert asked("notify")[-1]["position"] == "bottom_left"
        await shield.publish({"type": "event", "event": "reply", "notification_id": notify["notification_id"], "text": "Bob"})
        await shield.publish({"type": "event", "event": "key", "key": "KEYCODE_PROG_RED", "press": "long"})
        await _wait_for(lambda: len(events) == 2, "the events")
        assert events[0]["type"] == "reply" and events[0]["text"] == "Bob"
        assert events[1]["type"] == "key_pressed" and events[1]["key"] == "PROG_RED"

        # Trigger keys are given to the app after the options are saved
        options = await hass.config_entries.options.async_init(entry.entry_id)
        await hass.config_entries.options.async_configure(
            options["flow_id"], {"trigger_keys": ["PROG_RED"]}
        )
        await _wait_for(
            lambda: asked("key_triggers")[-1]["keys"] == ["KEYCODE_PROG_RED"],
            "the trigger keys",
        )

        # The cards are served
        from homeassistant.components.frontend import DATA_EXTRA_MODULE_URL

        assert any("src-cards.js" in url for url in hass.data[DATA_EXTRA_MODULE_URL].urls)
    finally:
        await hass.async_stop(force=True)
        await shield.stop()


def test_integration(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    asyncio.run(_scenario(tmp_path, monkeypatch))
