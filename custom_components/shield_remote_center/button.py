"""Actions without parameters."""

from __future__ import annotations

from typing import Any

from homeassistant.components.button import ButtonDeviceClass, ButtonEntity
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import ShieldConfigEntry
from .entity import ShieldEntity

# Key -> message sent to the app
BUTTONS: dict[str, tuple[str, dict[str, Any]]] = {
    "reboot": ("adb", {"action": "reboot", "wait": 90}),
    "repair": ("adb", {"action": "repair", "wait": 90}),
    "screensaver": ("screensaver", {}),
}


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ShieldConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    async_add_entities([ShieldButton(entry, key) for key in BUTTONS])


class ShieldButton(ShieldEntity, ButtonEntity):
    def __init__(self, entry: ShieldConfigEntry, key: str) -> None:
        super().__init__(entry, key)
        self._message_type, self._arguments = BUTTONS[key]
        if key == "reboot":
            self._attr_device_class = ButtonDeviceClass.RESTART

    async def async_press(self) -> None:
        await self.async_request(self._message_type, **self._arguments)
