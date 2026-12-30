"""Information about the Shield."""

from __future__ import annotations

from typing import Any

from homeassistant.components.sensor import SensorDeviceClass, SensorEntity
from homeassistant.const import EntityCategory, UnitOfInformation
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
            ForegroundAppSensor(entry, "foreground_app"),
            StorageSensor(entry, "storage_free"),
            StorageSensor(entry, "memory_free"),
            ValueSensor(entry, "android"),
            ValueSensor(entry, "app_version"),
            ValueSensor(entry, "adb"),
        ]
    )


class ForegroundAppSensor(ShieldEntity, SensorEntity):
    @property
    def native_value(self) -> str | None:
        app_id = self._device.get("foreground_app")
        return self._data.apps.get(app_id, app_id) or None

    @property
    def extra_state_attributes(self) -> dict[str, Any]:
        return {"app_id": self._device.get("foreground_app") or None}


class StorageSensor(ShieldEntity, SensorEntity):
    _attr_device_class = SensorDeviceClass.DATA_SIZE
    _attr_native_unit_of_measurement = UnitOfInformation.BYTES
    _attr_suggested_unit_of_measurement = UnitOfInformation.GIGABYTES
    _attr_suggested_display_precision = 1
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, entry: ShieldConfigEntry, key: str) -> None:
        super().__init__(entry, key)
        self._key = key

    @property
    def native_value(self) -> int | None:
        return self._device.get(self._key)


class ValueSensor(ShieldEntity, SensorEntity):
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, entry: ShieldConfigEntry, key: str) -> None:
        super().__init__(entry, key)
        self._key = key

    @property
    def native_value(self) -> str | None:
        return self._device.get(self._key)
