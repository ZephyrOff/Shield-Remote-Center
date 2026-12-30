"""The remote control of the Shield."""

from __future__ import annotations

import asyncio
from collections.abc import Iterable
from typing import Any

from homeassistant.components.remote import (
    ATTR_ACTIVITY,
    ATTR_DELAY_SECS,
    ATTR_HOLD_SECS,
    ATTR_NUM_REPEATS,
    DEFAULT_DELAY_SECS,
    DEFAULT_HOLD_SECS,
    RemoteEntity,
    RemoteEntityFeature,
)
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import ShieldConfigEntry
from .entity import ShieldEntity


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ShieldConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Only once the remote protocol is paired."""
    if entry.runtime_data.remote:
        async_add_entities([ShieldRemoteEntity(entry)])


class ShieldRemoteEntity(ShieldEntity, RemoteEntity):
    """Sends the keys with the Android TV remote protocol."""

    _attr_supported_features = RemoteEntityFeature.ACTIVITY

    def __init__(self, entry: ShieldConfigEntry) -> None:
        super().__init__(entry, "remote")
        self._remote = entry.runtime_data.remote

    @property
    def available(self) -> bool:
        return self._remote.available

    @property
    def is_on(self) -> bool | None:
        return self._remote.is_on

    async def async_turn_on(self, **kwargs: Any) -> None:
        """Wake the TV, or open a link or an application."""
        await self._remote.async_power(True)
        if activity := kwargs.get(ATTR_ACTIVITY):
            if "://" in activity:
                await self._remote.async_open_link(activity)
            else:
                await self.async_request("launch", app_id=self._data.app_id(activity))

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self._remote.async_power(False)

    async def async_send_command(self, command: Iterable[str], **kwargs: Any) -> None:
        """Keys such as DPAD_UP, HOME, BACK or MEDIA_PLAY_PAUSE, or 'text:...'."""
        repeats = kwargs.get(ATTR_NUM_REPEATS, 1)
        delay = kwargs.get(ATTR_DELAY_SECS, DEFAULT_DELAY_SECS)
        hold = kwargs.get(ATTR_HOLD_SECS, DEFAULT_HOLD_SECS)
        keys = list(command)
        for index in range(repeats * len(keys)):
            if index:
                await asyncio.sleep(delay)
            key = keys[index % len(keys)]
            if hold:
                await self._remote.async_key(key, "START_LONG")
                try:
                    await asyncio.sleep(hold)
                finally:
                    await self._remote.async_key(key, "END_LONG")
            else:
                await self._remote.async_key(key)
