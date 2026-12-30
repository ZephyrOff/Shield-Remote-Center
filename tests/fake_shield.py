"""A fake Shield app: the local API over TLS with a self signed certificate."""

from __future__ import annotations

import datetime
import hashlib
from pathlib import Path
import ssl
from typing import Any

from aiohttp import WSMsgType, web
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

TOKEN = "secret"


class FakeShield:
    def __init__(self, directory: Path) -> None:
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "SRC")])
        now = datetime.datetime.now(datetime.UTC)
        certificate = (
            x509.CertificateBuilder()
            .subject_name(name)
            .issuer_name(name)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=1))
            .sign(key, hashes.SHA256())
        )
        self.fingerprint = hashlib.sha256(
            certificate.public_bytes(serialization.Encoding.DER)
        ).hexdigest()
        (directory / "cert.pem").write_bytes(
            certificate.public_bytes(serialization.Encoding.PEM)
        )
        (directory / "key.pem").write_bytes(
            key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        self._context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self._context.load_cert_chain(directory / "cert.pem", directory / "key.pem")
        # What Home Assistant asked
        self.requests: list[dict[str, Any]] = []
        self.field_text = "stran"
        self._sockets: set[web.WebSocketResponse] = set()
        self._runner: web.AppRunner | None = None
        self.port = 0

    async def start(self) -> None:
        app = web.Application()
        app.router.add_get("/ws", self._handle)
        self._runner = web.AppRunner(app)
        await self._runner.setup()
        site = web.TCPSite(self._runner, "127.0.0.1", 0, ssl_context=self._context)
        await site.start()
        self.port = self._runner.addresses[0][1]

    async def stop(self) -> None:
        for socket in list(self._sockets):
            await socket.close()
        await self._runner.cleanup()

    async def publish(self, message: dict[str, Any]) -> None:
        for socket in self._sockets:
            await socket.send_json(message)

    async def publish_keyboard(self) -> None:
        await self.publish(
            {
                "type": "keyboard",
                "active": True,
                "text": self.field_text,
                "hint": "",
                "password": False,
            }
        )

    async def _handle(self, request: web.Request) -> web.StreamResponse:
        if request.headers.get("Authorization") != f"Bearer {TOKEN}":
            return web.Response(status=401)
        socket = web.WebSocketResponse()
        await socket.prepare(request)
        self._sockets.add(socket)
        await socket.send_json(
            {
                "type": "state",
                "state": "playing",
                "app_id": "com.netflix.ninja",
                "title": "A film",
                "artist": "Someone",
                "duration_ms": 60000,
                "position_ms": 1000,
                "position_updated_at": "2026-01-01T00:00:00.000Z",
                "supported_actions": ["play", "pause", "next"],
                "artwork_id": None,
            }
        )
        await socket.send_json(
            {
                "type": "device",
                "foreground_app": "com.netflix.ninja",
                "storage_free": 2_000_000_000,
                "android": "11",
                "adb": "connected",
                "accessibility": True,
            }
        )
        async for message in socket:
            if message.type != WSMsgType.TEXT:
                continue
            data = message.json()
            self.requests.append(data)
            result: dict[str, Any] = {"id": data["id"], "type": "result", "ok": True}
            if data["type"] == "apps":
                result["data"] = [{"id": "com.netflix.ninja", "name": "Netflix"}]
            elif data["type"] == "adb" and data["action"] == "shell":
                result.update(ok=False, error="maintenance_disabled")
            elif data["type"] == "keyboard_set":
                self.field_text = data["text"]
            await socket.send_json(result)
        self._sockets.discard(socket)
        return socket
