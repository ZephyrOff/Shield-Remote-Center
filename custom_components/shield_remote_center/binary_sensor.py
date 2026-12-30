"""Whether a text field is focused, and the permissions of the app."""

from __future__ import annotations

from homeassistant.components.binary_sensor import BinarySensorEntity
from homeassistant.const import EntityCategory
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import ShieldConfigEntry
from .entity import ShieldEntity


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ShieldConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    async_add_entities(
        [
            KeyboardSensor(entry, "keyboard"),
            PermissionSensor(entry, "accessibility"),
            PermissionSensor(entry, "overlay"),
            PermissionSensor(entry, "notification_listener"),
        ]
    )


class KeyboardSensor(ShieldEntity, BinarySensorEntity):
    @property
    def is_on(self) -> bool:
        return bool((self._client.keyboard or {}).get("active"))


class PermissionSensor(ShieldEntity, BinarySensorEntity):
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, entry: ShieldConfigEntry, key: str) -> None:
        super().__init__(entry, key)
        self._key = key

    @property
    def is_on(self) -> bool | None:
        return self._device.get(self._key)
