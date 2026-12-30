"""Media player entity for the Shield, with the notification and typing services."""

from __future__ import annotations

import base64
from datetime import datetime
from typing import Any

import voluptuous as vol

from homeassistant.components import media_source
from homeassistant.components.media_player import (
    BrowseMedia,
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
    MediaPlayerState,
    async_process_play_media_url,
)
from homeassistant.core import HomeAssistant, SupportsResponse, callback
from homeassistant.exceptions import HomeAssistantError, ServiceValidationError
from homeassistant.helpers import config_validation as cv, entity_platform
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback
from homeassistant.util import dt as dt_util

from . import ShieldConfigEntry
from .client import ShieldCommandError, ShieldConnectionError
from .const import (
    APP_NAMES,
    ATTR_KIND,
    EVENT_NOTIFICATION,
    KIND_BANNER,
    KIND_CAMERA,
    KIND_POPUP,
    KIND_TOAST,
    KINDS,
    SERVICE_DISMISS,
)
from .entity import ShieldEntity
from .notifications import DISMISS_SCHEMA, SEND_SCHEMAS, NotificationManager

FEATURES = {
    "play": MediaPlayerEntityFeature.PLAY,
    "pause": MediaPlayerEntityFeature.PAUSE,
    "stop": MediaPlayerEntityFeature.STOP,
    "seek": MediaPlayerEntityFeature.SEEK,
    "next": MediaPlayerEntityFeature.NEXT_TRACK,
    "previous": MediaPlayerEntityFeature.PREVIOUS_TRACK,
}
STATES = {
    "playing": MediaPlayerState.PLAYING,
    "paused": MediaPlayerState.PAUSED,
    "idle": MediaPlayerState.IDLE,
}
# Name of the service -> fields
SERVICES: dict[str, dict[Any, Any]] = {
    "send_text": {
        vol.Required("text"): cv.string,
        vol.Optional("replace", default=False): cv.boolean,
        vol.Optional("submit", default=False): cv.boolean,
    },
    "delete_text": {
        vol.Optional("count", default=1): vol.All(vol.Coerce(int), vol.Range(min=1, max=500))
    },
    "submit_text": {},
    "force_stop": {vol.Required("app"): cv.string},
    "install_apk": {vol.Required("url"): cv.url},
}


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ShieldConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up the media player and its services."""
    platform = entity_platform.async_get_current_platform()
    for kind in KINDS:
        platform.async_register_entity_service(
            f"send_{kind}", SEND_SCHEMAS[kind], f"async_send_{kind}"
        )
    platform.async_register_entity_service(
        SERVICE_DISMISS, DISMISS_SCHEMA, "async_dismiss_overlay"
    )
    for name, schema in SERVICES.items():
        platform.async_register_entity_service(name, schema, f"async_{name}")
    platform.async_register_entity_service(
        "adb_shell",
        {vol.Required("command"): cv.string},
        "async_adb_shell",
        supports_response=SupportsResponse.OPTIONAL,
    )
    async_add_entities([ShieldMediaPlayer(hass, entry)])


class ShieldMediaPlayer(ShieldEntity, MediaPlayerEntity):
    """What is playing, fed by the app; power and volume go through the remote protocol."""

    _attr_name = None

    def __init__(self, hass: HomeAssistant, entry: ShieldConfigEntry) -> None:
        super().__init__(entry)
        self._remote = entry.runtime_data.remote
        self._notifications = NotificationManager(hass, self._client, self)

    async def async_added_to_hass(self) -> None:
        """Subscribe to client updates."""
        await super().async_added_to_hass()
        self.async_on_remove(self._client.add_event_listener(self._handle_event))
        self.async_on_remove(self._notifications.async_reset)

    @callback
    def _handle_event(self, data: dict[str, Any]) -> None:
        if data.get("event") != "key":
            self._notifications.handle_event(data)
            return
        self.hass.bus.async_fire(
            EVENT_NOTIFICATION,
            {
                "entity_id": self.entity_id,
                "type": "key_pressed",
                "key": str(data.get("key", "")).removeprefix("KEYCODE_"),
                "press": data.get("press"),
            },
        )

    @callback
    def _handle_update(self) -> None:
        if not self._client.available:
            # The notifications of the Shield are gone with the connection
            self._notifications.async_reset()
        self.async_write_ha_state()

    @property
    def _state_data(self) -> dict[str, Any]:
        return self._client.state or {}

    @property
    def available(self) -> bool:
        """Unavailable while the Shield is unreachable."""
        return self._client.available or bool(self._remote and self._remote.available)

    @property
    def state(self) -> MediaPlayerState | None:
        if self._remote and self._remote.is_on is False:
            return MediaPlayerState.OFF
        if not self._client.available:
            return MediaPlayerState.ON
        return STATES.get(self._state_data.get("state"))

    @property
    def supported_features(self) -> MediaPlayerEntityFeature:
        features = MediaPlayerEntityFeature(0)
        if self._client.available:
            features |= (
                MediaPlayerEntityFeature.PLAY_MEDIA
                | MediaPlayerEntityFeature.BROWSE_MEDIA
                | MediaPlayerEntityFeature.SELECT_SOURCE
            )
            for action in self._state_data.get("supported_actions", []):
                features |= FEATURES.get(action, MediaPlayerEntityFeature(0))
        if self._remote and self._remote.available:
            features |= (
                MediaPlayerEntityFeature.TURN_ON
                | MediaPlayerEntityFeature.TURN_OFF
                | MediaPlayerEntityFeature.VOLUME_STEP
                | MediaPlayerEntityFeature.VOLUME_MUTE
            )
        return features

    @property
    def volume_level(self) -> float | None:
        volume = self._remote.volume if self._remote else None
        return volume[0] if volume else None

    @property
    def is_volume_muted(self) -> bool | None:
        volume = self._remote.volume if self._remote else None
        return volume[1] if volume else None

    @property
    def media_title(self) -> str | None:
        return self._state_data.get("title")

    @property
    def media_artist(self) -> str | None:
        return self._state_data.get("artist")

    @property
    def media_album_name(self) -> str | None:
        return self._state_data.get("album")

    @property
    def media_image_hash(self) -> str | None:
        return self._state_data.get("artwork_id")

    async def async_get_media_image(self) -> tuple[bytes | None, str | None]:
        try:
            data = await self._client.async_request("artwork")
        except (ShieldConnectionError, ShieldCommandError):
            return None, None
        return base64.b64decode(data["image"]), data["content_type"]

    @property
    def media_duration(self) -> int | None:
        duration = self._state_data.get("duration_ms")
        return None if duration is None else duration // 1000

    @property
    def media_position(self) -> int | None:
        position = self._state_data.get("position_ms")
        return None if position is None else position // 1000

    @property
    def media_position_updated_at(self) -> datetime | None:
        value = self._state_data.get("position_updated_at")
        return dt_util.parse_datetime(value) if value else None

    @property
    def app_id(self) -> str | None:
        return self._state_data.get("app_id") or self._device.get("foreground_app") or None

    @property
    def app_name(self) -> str | None:
        app_id = self.app_id
        if not app_id:
            return None
        return self._data.apps.get(app_id) or APP_NAMES.get(app_id, app_id)

    @property
    def source(self) -> str | None:
        return self._data.apps.get(self._device.get("foreground_app", ""))

    @property
    def source_list(self) -> list[str] | None:
        return list(self._data.apps.values()) or None

    @property
    def extra_state_attributes(self) -> dict[str, Any]:
        keyboard = self._client.keyboard or {}
        return {
            "keyboard_active": bool(keyboard.get("active")),
            "keyboard_text": keyboard.get("text", ""),
            "keyboard_hint": keyboard.get("hint", ""),
            "keyboard_password": bool(keyboard.get("password")),
        }

    async def async_select_source(self, source: str) -> None:
        await self.async_request("launch", app_id=self._data.app_id(source))

    async def async_play_media(self, media_type: str, media_id: str, **kwargs: Any) -> None:
        """An application, a link to open, or a sound such as a text to speech."""
        if media_type == "app":
            await self.async_request("launch", app_id=self._data.app_id(media_id))
            return
        is_sound = str(media_type).startswith(("audio", "music"))
        if media_source.is_media_source_id(media_id):
            item = await media_source.async_resolve_media(self.hass, media_id, self.entity_id)
            media_id, is_sound = item.url, item.mime_type.startswith("audio")
            if not is_sound:
                raise ServiceValidationError("Only sounds can be played from the media library")
        if is_sound:
            await self.async_request(
                "play_sound", url=async_process_play_media_url(self.hass, media_id)
            )
        elif media_type == "url":
            await self.async_request("launch", url=media_id)
        else:
            raise ServiceValidationError(f"Unsupported media type: {media_type}")

    async def async_browse_media(
        self, media_content_type: str | None = None, media_content_id: str | None = None
    ) -> BrowseMedia:
        return await media_source.async_browse_media(
            self.hass,
            media_content_id,
            content_filter=lambda item: item.media_content_type.startswith("audio/"),
        )

    async def async_turn_on(self) -> None:
        await self._remote.async_power(True)

    async def async_turn_off(self) -> None:
        await self._remote.async_power(False)

    async def async_volume_up(self) -> None:
        await self._remote.async_key("VOLUME_UP")

    async def async_volume_down(self) -> None:
        await self._remote.async_key("VOLUME_DOWN")

    async def async_mute_volume(self, mute: bool) -> None:
        if self.is_volume_muted is not mute:
            await self._remote.async_key("VOLUME_MUTE")

    async def async_send_text(self, text: str, replace: bool, submit: bool) -> None:
        await self._data.keyboard.async_type(text, replace)
        if submit:
            await self._data.keyboard.async_submit()

    async def async_delete_text(self, count: int) -> None:
        await self._data.keyboard.async_delete(count)

    async def async_submit_text(self) -> None:
        await self._data.keyboard.async_submit()

    async def async_force_stop(self, app: str) -> None:
        await self.async_request("adb", action="force_stop", app_id=self._data.app_id(app), wait=90)

    async def async_adb_shell(self, command: str) -> dict[str, Any]:
        output = await self.async_request("adb", action="shell", command=command, wait=60)
        return {"output": output}

    async def async_install_apk(self, url: str) -> None:
        await self.async_request("adb", action="install", url=url, wait=240)

    async def _send(self, command: str, **kwargs: Any) -> None:
        try:
            await self._client.async_command(command, **kwargs)
        except ShieldConnectionError as err:
            raise HomeAssistantError("The Shield is unreachable") from err
        except ShieldCommandError as err:
            raise HomeAssistantError(f"The Shield refused '{command}': {err}") from err

    async def async_media_play(self) -> None:
        await self._send("play")

    async def async_media_pause(self) -> None:
        await self._send("pause")

    async def async_media_stop(self) -> None:
        await self._send("stop")

    async def async_media_next_track(self) -> None:
        await self._send("next")

    async def async_media_previous_track(self) -> None:
        await self._send("previous")

    async def async_media_seek(self, position: float) -> None:
        """Seek to a position given in seconds."""
        await self._send("seek", position_ms=int(position * 1000))

    async def async_send_toast(self, **kwargs: Any) -> None:
        """Display a toast."""
        await self._notifications.async_send(KIND_TOAST, kwargs, self._context)

    async def async_send_banner(self, **kwargs: Any) -> None:
        """Display a banner."""
        await self._notifications.async_send(KIND_BANNER, kwargs, self._context)

    async def async_send_popup(self, **kwargs: Any) -> None:
        """Display a popup."""
        await self._notifications.async_send(KIND_POPUP, kwargs, self._context)

    async def async_send_camera(self, **kwargs: Any) -> None:
        """Display a camera."""
        await self._notifications.async_send(KIND_CAMERA, kwargs, self._context)

    async def async_dismiss_overlay(self, **kwargs: Any) -> None:
        """Close the notifications of a kind, or all of them."""
        await self._notifications.async_dismiss(kwargs.get(ATTR_KIND))
