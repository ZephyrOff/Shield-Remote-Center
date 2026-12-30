"""Base of the entities of a Shield."""

from __future__ import annotations

from typing import Any

from homeassistant.const import CONF_HOST, CONF_PORT
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.entity import Entity

from . import ShieldConfigEntry
from .client import ShieldCommandError, ShieldConnectionError
from .const import DOMAIN

ERRORS = {
    "adb_disabled": "Enable ADB in the settings of the app on the Shield",
    "adb_unauthorized": "ADB is not authorized: connect it from the settings of the app",
    "adb_unreachable": "ADB is unreachable: enable network debugging on the Shield",
    "maintenance_disabled": "Enable the maintenance mode in the settings of the app on the Shield",
    "unknown_app": "This application is not installed",
}


class ShieldEntity(Entity):
    """Fed by the information pushed by the app."""

    _attr_has_entity_name = True
    _attr_should_poll = False

    def __init__(self, entry: ShieldConfigEntry, key: str | None = None) -> None:
        self._data = entry.runtime_data
        self._client = entry.runtime_data.client
        base = entry.unique_id or entry.entry_id
        self._attr_unique_id = f"{base}_{key}" if key else base
        if key:
            self._attr_translation_key = key
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, base)},
            name=f"Shield ({entry.data[CONF_HOST]}:{entry.data[CONF_PORT]})",
            manufacturer="NVIDIA",
            model="Shield",
        )

    async def async_added_to_hass(self) -> None:
        self.async_on_remove(self._client.add_listener(self._handle_update))

    @callback
    def _handle_update(self) -> None:
        self.async_write_ha_state()

    @property
    def available(self) -> bool:
        return self._client.available

    @property
    def _device(self) -> dict[str, Any]:
        return self._client.device or {}

    async def async_request(self, message_type: str, **kwargs: Any) -> Any:
        """Ask the app, with errors the user understands."""
        try:
            return await self._client.async_request(message_type, **kwargs)
        except ShieldConnectionError as err:
            raise HomeAssistantError("The Shield is unreachable") from err
        except ShieldCommandError as err:
            code = str(err)
            raise HomeAssistantError(
                ERRORS.get(code, f"The Shield refused the request: {code}")
            ) from err
