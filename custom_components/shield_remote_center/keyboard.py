"""Typing on the Shield.

When the app sees the focused text field, its content is replaced as a whole, which is exact. Some
applications draw their own keyboard: the keys of the Android TV remote protocol are sent instead,
when it is paired.
"""

from __future__ import annotations

import asyncio
from typing import Any

from homeassistant.exceptions import HomeAssistantError

from .client import ShieldClient, ShieldCommandError, ShieldConnectionError
from .remote_control import ShieldRemote


class ShieldKeyboard:
    """Types in the order of the requests, even when they arrive together."""

    def __init__(self, client: ShieldClient, remote: ShieldRemote | None) -> None:
        self._client = client
        self._remote = remote
        self._lock = asyncio.Lock()
        # The content of the password fields is not sent by the app: what was typed is kept here
        self._password = ""

    @property
    def _field(self) -> dict[str, Any] | None:
        keyboard = self._client.keyboard
        return keyboard if keyboard and keyboard.get("active") else None

    def _content(self, field: dict[str, Any]) -> str:
        if field.get("password"):
            return self._password
        self._password = ""
        return field.get("text", "")

    async def _request(self, message_type: str, **kwargs: Any) -> None:
        try:
            await self._client.async_request(message_type, **kwargs)
        except ShieldConnectionError as err:
            raise HomeAssistantError("The Shield is unreachable") from err
        except ShieldCommandError as err:
            raise HomeAssistantError(f"The Shield could not type: {err}") from err

    async def _set(self, field: dict[str, Any], text: str) -> None:
        await self._request("keyboard_set", text=text)
        if field.get("password"):
            self._password = text
        else:
            # Don't wait for the app to report it: the next request builds on it
            field["text"] = text
            self._client.notify_listeners()

    def _require_remote(self) -> ShieldRemote:
        if self._remote is None:
            raise HomeAssistantError("No text field is focused on the Shield")
        return self._remote

    async def async_type(self, text: str, replace: bool = False) -> None:
        """Add text to the field, or replace its content."""
        async with self._lock:
            if field := self._field:
                await self._set(field, text if replace else self._content(field) + text)
            elif text:
                await self._require_remote().async_text(text)

    async def async_delete(self, count: int) -> None:
        """Erase the last characters."""
        async with self._lock:
            if field := self._field:
                await self._set(field, self._content(field)[:-count])
            else:
                remote = self._require_remote()
                for _ in range(count):
                    await remote.async_key("DEL")

    async def async_submit(self) -> None:
        """Validate, like the Enter key."""
        async with self._lock:
            if self._field:
                try:
                    await self._client.async_request("keyboard_submit")
                    self._password = ""
                    return
                except ShieldConnectionError as err:
                    raise HomeAssistantError("The Shield is unreachable") from err
                except ShieldCommandError:
                    if self._remote is None:
                        raise HomeAssistantError("The Shield could not validate") from None
            await self._require_remote().async_key("ENTER")
