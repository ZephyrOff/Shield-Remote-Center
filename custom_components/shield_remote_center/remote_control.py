"""The Android TV remote protocol: keys, power, volume and text, as the Google TV remote does.

It only needs a pairing code displayed by the TV, no developer mode.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable
import logging

from androidtvremote2 import (
    AndroidTVRemote,
    CannotConnect,
    ConnectionClosed,
    InvalidAuth,
)

from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.storage import STORAGE_DIR

from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

CONNECT_TIMEOUT = 10


def create_api(hass: HomeAssistant, host: str) -> AndroidTVRemote:
    """One certificate for all the Shields: the TV recognizes Home Assistant with it."""
    return AndroidTVRemote(
        client_name="Home Assistant SRC",
        certfile=hass.config.path(STORAGE_DIR, f"{DOMAIN}_cert.pem"),
        keyfile=hass.config.path(STORAGE_DIR, f"{DOMAIN}_key.pem"),
        host=host,
        loop=hass.loop,
        enable_ime=True,
    )


class ShieldRemote:
    """Keeps the connection to the remote service of the TV."""

    def __init__(self, hass: HomeAssistant, host: str, notify: Callable[[], None]) -> None:
        self._api = create_api(hass, host)
        self._notify = notify
        self._task: asyncio.Task | None = None
        self.available = False

    @property
    def is_on(self) -> bool | None:
        return self._api.is_on if self.available else None

    @property
    def volume(self) -> tuple[float, bool] | None:
        """Level between 0 and 1, and whether muted."""
        info = self._api.volume_info if self.available else None
        if not info or not info.get("max"):
            return None
        return info["level"] / info["max"], bool(info["muted"])

    def start(self, hass: HomeAssistant) -> None:
        """Connect in the background: the TV may be asleep."""
        self._api.add_is_on_updated_callback(lambda _: self._notify())
        self._api.add_volume_info_updated_callback(lambda _: self._notify())
        self._api.add_is_available_updated_callback(self._available_changed)
        self._task = hass.async_create_background_task(self._connect(), f"{DOMAIN} remote")

    def _available_changed(self, available: bool) -> None:
        self.available = available
        self._notify()

    def _invalid_auth(self) -> None:
        _LOGGER.error("The TV no longer accepts the remote: pair it again in the integration")
        self._available_changed(False)

    async def _connect(self) -> None:
        await self._api.async_generate_cert_if_missing()
        backoff = 1
        while True:
            try:
                async with asyncio.timeout(CONNECT_TIMEOUT):
                    await self._api.async_connect()
                break
            except InvalidAuth:
                self._invalid_auth()
                return
            except (CannotConnect, ConnectionClosed, TimeoutError) as err:
                _LOGGER.debug("Remote service unreachable: %s", err)
                await asyncio.sleep(backoff)
                backoff = min(backoff * 2, 30)
        self._available_changed(True)
        self._api.keep_reconnecting(self._invalid_auth)

    def stop(self) -> None:
        if self._task:
            self._task.cancel()
            self._task = None
        self._api.disconnect()

    def _run(self, action: Callable[[AndroidTVRemote], None]) -> None:
        try:
            action(self._api)
        except ConnectionClosed as err:
            raise HomeAssistantError("The remote service of the TV is not connected") from err
        except ValueError as err:
            raise HomeAssistantError(f"Unknown key or text: {err}") from err

    async def async_key(self, key: str, direction: str = "SHORT") -> None:
        """Send a key, e.g. DPAD_UP or HOME. Direction: SHORT, START_LONG or END_LONG."""
        self._run(lambda api: api.send_key_command(key, direction))

    async def async_text(self, text: str) -> None:
        self._run(lambda api: api.send_text(text))

    async def async_open_link(self, link: str) -> None:
        self._run(lambda api: api.send_launch_app_command(link))

    async def async_power(self, on: bool) -> None:
        """The power key toggles: only press it when needed."""
        if self.is_on is not on:
            await self.async_key("POWER")
