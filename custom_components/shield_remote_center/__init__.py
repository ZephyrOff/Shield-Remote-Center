"""SRC - Shield Remote Center."""

from __future__ import annotations

from pathlib import Path

from homeassistant.components.frontend import add_extra_js_url
from homeassistant.components.http import StaticPathConfig
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import CONF_HOST, CONF_PORT, Platform
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.typing import ConfigType
from homeassistant.loader import async_get_integration

from .client import ShieldClient
from .const import (
    CONF_FINGERPRINT,
    CONF_REMOTE,
    CONF_TOKEN,
    CONF_TRIGGER_KEYS,
    DOMAIN,
)
from .data import ShieldData
from .keyboard import ShieldKeyboard
from .remote_control import ShieldRemote

PLATFORMS = [
    Platform.BINARY_SENSOR,
    Platform.BUTTON,
    Platform.MEDIA_PLAYER,
    Platform.REMOTE,
    Platform.SENSOR,
]
CONFIG_SCHEMA = cv.config_entry_only_config_schema(DOMAIN)

type ShieldConfigEntry = ConfigEntry[ShieldData]


async def async_setup(hass: HomeAssistant, config: ConfigType) -> bool:
    """Serve the Lovelace cards and load them in the dashboards."""
    url = f"/{DOMAIN}/src-cards.js"
    path = Path(__file__).parent / "frontend" / "src-cards.js"
    await hass.http.async_register_static_paths(
        [StaticPathConfig(url, str(path), False)]
    )
    integration = await async_get_integration(hass, DOMAIN)
    add_extra_js_url(hass, f"{url}?v={integration.version}")
    return True


async def async_setup_entry(hass: HomeAssistant, entry: ShieldConfigEntry) -> bool:
    """Set up from a config entry. The entities stay unavailable until the Shield answers."""

    @callback
    def _save_fingerprint(fingerprint: str) -> None:
        hass.config_entries.async_update_entry(
            entry, data={**entry.data, CONF_FINGERPRINT: fingerprint}
        )

    client = ShieldClient(
        async_get_clientsession(hass),
        entry.data[CONF_HOST],
        entry.data[CONF_PORT],
        entry.data[CONF_TOKEN],
        entry.data.get(CONF_FINGERPRINT),
        _save_fingerprint,
    )
    remote = None
    if entry.data.get(CONF_REMOTE):
        remote = ShieldRemote(hass, entry.data[CONF_HOST], client.notify_listeners)
    data = ShieldData(
        client,
        remote,
        ShieldKeyboard(client, remote),
        entry.options.get(CONF_TRIGGER_KEYS, []),
    )
    entry.runtime_data = data
    entry.async_on_unload(
        client.add_listener(callback(lambda: data.async_handle_update(hass)))
    )
    client.start()
    if remote:
        remote.start(hass)
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    return True


async def async_unload_entry(hass: HomeAssistant, entry: ShieldConfigEntry) -> bool:
    """Unload a config entry."""
    unloaded = await hass.config_entries.async_unload_platforms(entry, PLATFORMS)
    if unloaded:
        await entry.runtime_data.client.stop()
        if entry.runtime_data.remote:
            entry.runtime_data.remote.stop()
    return unloaded
