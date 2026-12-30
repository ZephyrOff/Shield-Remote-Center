"""What the platforms of a Shield share."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
import logging

from homeassistant.core import HomeAssistant, callback

from .client import ShieldClient, ShieldCommandError, ShieldConnectionError
from .keyboard import ShieldKeyboard
from .remote_control import ShieldRemote

_LOGGER = logging.getLogger(__name__)


@dataclass
class ShieldData:
    """The two connections to a Shield and what is known about it."""

    client: ShieldClient
    remote: ShieldRemote | None
    keyboard: ShieldKeyboard
    trigger_keys: list[str]
    # Package name -> name of the applications of the launcher
    apps: dict[str, str] = field(default_factory=dict)
    _connected: bool = False
    _task: asyncio.Task | None = None

    @callback
    def async_handle_update(self, hass: HomeAssistant) -> None:
        """Each time the app reconnects, give it the trigger keys and read the applications."""
        connected = self.client.available
        if connected and not self._connected:
            self._task = hass.async_create_background_task(
                self._async_initialize(), "shield_remote_center initialization"
            )
        self._connected = connected

    async def _async_initialize(self) -> None:
        try:
            await self.client.async_request(
                "key_triggers", keys=[f"KEYCODE_{key}" for key in self.trigger_keys]
            )
            await self.async_refresh_apps()
        except (ShieldConnectionError, ShieldCommandError) as err:
            _LOGGER.debug("Initialization failed, is the app up to date? %s", err)

    async def async_refresh_apps(self) -> None:
        apps = await self.client.async_request("apps")
        self.apps = {app["id"]: app["name"] for app in apps or []}
        self.client.notify_listeners()

    def app_id(self, app: str) -> str:
        """The package name of an application given by its name or package name."""
        if app in self.apps:
            return app
        return next(
            (key for key, name in self.apps.items() if name.casefold() == app.casefold()),
            app,
        )
