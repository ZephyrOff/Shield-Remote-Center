"""Config flow of SRC: the app first, then the optional pairing of the remote protocol."""

from __future__ import annotations

import asyncio
from typing import Any

from androidtvremote2 import CannotConnect, ConnectionClosed, InvalidAuth
import voluptuous as vol

from homeassistant.config_entries import (
    SOURCE_RECONFIGURE,
    ConfigEntry,
    ConfigFlow,
    ConfigFlowResult,
    OptionsFlowWithReload,
)
from homeassistant.const import CONF_HOST, CONF_PORT
from homeassistant.core import callback
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.service_info.zeroconf import ZeroconfServiceInfo

from .client import ShieldAuthError, ShieldConnectionError, async_validate
from .const import (
    CONF_FINGERPRINT,
    CONF_REMOTE,
    CONF_TOKEN,
    CONF_TRIGGER_KEYS,
    DEFAULT_PORT,
    DOMAIN,
    TRIGGER_KEYS,
)
from .remote_control import create_api

PAIRING_TIMEOUT = 15


class ShieldMediaConfigFlow(ConfigFlow, domain=DOMAIN):
    """Handle a config flow."""

    VERSION = 1

    def __init__(self) -> None:
        self._host: str = ""
        self._port: int = DEFAULT_PORT
        self._data: dict[str, Any] = {}
        self._api = None

    @staticmethod
    @callback
    def async_get_options_flow(config_entry: ConfigEntry) -> ShieldOptionsFlow:
        return ShieldOptionsFlow()

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Ask for host, port and token, and validate by connecting."""
        errors: dict[str, str] = {}
        if user_input is not None:
            host = user_input[CONF_HOST].strip()
            port = user_input[CONF_PORT]
            token = user_input[CONF_TOKEN].strip()
            if self.source != SOURCE_RECONFIGURE:
                await self.async_set_unique_id(f"{host}:{port}")
                self._abort_if_unique_id_configured()
            try:
                fingerprint = await async_validate(
                    async_get_clientsession(self.hass), host, port, token
                )
            except ShieldAuthError:
                errors["base"] = "invalid_auth"
            except ShieldConnectionError:
                errors["base"] = "cannot_connect"
            else:
                self._data.update(
                    {
                        CONF_HOST: host,
                        CONF_PORT: port,
                        CONF_TOKEN: token,
                        CONF_FINGERPRINT: fingerprint,
                    }
                )
                if self.source == SOURCE_RECONFIGURE:
                    return self._finish()
                return await self.async_step_remote()
            self._host, self._port = host, port

        return self.async_show_form(
            step_id="user",
            data_schema=vol.Schema(
                {
                    vol.Required(CONF_HOST, default=self._host): str,
                    vol.Required(CONF_PORT, default=self._port): int,
                    vol.Required(CONF_TOKEN): str,
                }
            ),
            errors=errors,
        )

    async def async_step_zeroconf(
        self, discovery_info: ZeroconfServiceInfo
    ) -> ConfigFlowResult:
        """Handle mDNS discovery: the pairing token still has to be entered."""
        self._host = str(discovery_info.ip_address)
        self._port = discovery_info.port or DEFAULT_PORT
        await self.async_set_unique_id(f"{self._host}:{self._port}")
        self._abort_if_unique_id_configured()
        return await self.async_step_user()

    async def async_step_reconfigure(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        entry = self._get_reconfigure_entry()
        self._data = dict(entry.data)
        self._host = entry.data[CONF_HOST]
        self._port = entry.data[CONF_PORT]
        return self.async_show_menu(step_id="reconfigure", menu_options=["user", "pair"])

    async def async_step_remote(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Offer to control the TV like its remote control."""
        return self.async_show_menu(step_id="remote", menu_options=["pair", "skip"])

    async def async_step_skip(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        return self._finish()

    async def async_step_pair(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """The TV displays a code, which is asked here."""
        errors: dict[str, str] = {}
        if user_input is not None and self._api:
            try:
                async with asyncio.timeout(PAIRING_TIMEOUT):
                    await self._api.async_finish_pairing(user_input["code"].strip())
            except InvalidAuth:
                errors["base"] = "invalid_code"
            except (CannotConnect, ConnectionClosed, TimeoutError):
                errors["base"] = "pairing_failed"
                self._api = None
            else:
                self._data[CONF_REMOTE] = True
                return self._finish()

        if self._api is None:
            try:
                api = create_api(self.hass, self._data[CONF_HOST])
                await api.async_generate_cert_if_missing()
                async with asyncio.timeout(PAIRING_TIMEOUT):
                    await api.async_start_pairing()
                self._api = api
            except (CannotConnect, ConnectionClosed, TimeoutError):
                return self.async_abort(reason="remote_unreachable")

        return self.async_show_form(
            step_id="pair",
            data_schema=vol.Schema({vol.Required("code"): str}),
            errors=errors,
        )

    def _finish(self) -> ConfigFlowResult:
        if self.source == SOURCE_RECONFIGURE:
            entry = self._get_reconfigure_entry()
            return self.async_update_reload_and_abort(entry, data=self._data)
        return self.async_create_entry(
            title=f"SRC ({self._data[CONF_HOST]})", data=self._data
        )


class ShieldOptionsFlow(OptionsFlowWithReload):
    """Keys of the remote control which trigger automations."""

    async def async_step_init(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        if user_input is not None:
            return self.async_create_entry(data=user_input)
        current = self.config_entry.options.get(CONF_TRIGGER_KEYS, [])
        return self.async_show_form(
            step_id="init",
            data_schema=vol.Schema(
                {
                    vol.Optional(CONF_TRIGGER_KEYS, default=current): cv.multi_select(
                        {key: key for key in TRIGGER_KEYS}
                    )
                }
            ),
        )
