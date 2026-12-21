"""The pinned HTTPS home route: one certificate made once, the same app on a TLS port, its fingerprint told."""

from __future__ import annotations

import asyncio
import hashlib
import socket
import ssl
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path

import httpx
import pytest
from cryptography import x509
from httpx import ASGITransport, AsyncClient

from app.container import Container
from app.infra.crypto import Crypto
from app.infra.settings import AppSettings
from app.infra.tls import ensure_certificate, fingerprint
from app.main import create_app
from app.services.home_discovery import HubAdvert
from app.services.home_https import HomeHttps
from tests.conftest import Api

HUB_ID = "0123456789abcdef"


def file_sha256(cert: Path) -> str:
    return fingerprint(x509.load_pem_x509_certificate(cert.read_bytes()))


@pytest.fixture
def settings(settings: AppSettings) -> AppSettings:
    # Any free port on loopback: the route's own, not a guess at one nobody else uses.
    return settings.model_copy(update={"https_enabled": True, "https_host": "127.0.0.1", "https_port": 0})


@asynccontextmanager
async def running(settings: AppSettings, container: Container) -> AsyncIterator[Api]:
    """The hub as the container runs it (background work started), with the admin signed in on HTTP."""
    app = create_app(settings, container=container, start_background=True)
    async with (
        app.router.lifespan_context(app),
        AsyncClient(transport=ASGITransport(app=app), base_url="http://hub.test") as client,
    ):
        a = Api(client, container)
        await a.login_admin()
        yield a


def presented_sha256(port: int) -> str:
    """SHA-256 of the certificate the listener shows, checking nothing: what a pinning client hashes."""
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    with socket.create_connection(("127.0.0.1", port), timeout=5) as raw, ctx.wrap_socket(raw) as tls:
        der = tls.getpeercert(binary_form=True)
    assert der is not None
    return hashlib.sha256(der).hexdigest()


def test_the_certificate_is_made_once_and_reused(tmp_path: Path) -> None:
    first = ensure_certificate(tmp_path / "tls", HUB_ID)
    assert first.cert_path.is_file() and first.key_path.is_file()
    assert first.key_path.stat().st_mode & 0o777 == 0o600
    assert len(first.sha256) == 64 and first.sha256 == file_sha256(first.cert_path)
    cert_bytes, key_bytes = first.cert_path.read_bytes(), first.key_path.read_bytes()
    again = ensure_certificate(tmp_path / "tls", HUB_ID)
    assert again == first
    assert again.cert_path.read_bytes() == cert_bytes and again.key_path.read_bytes() == key_bytes
    names = x509.load_pem_x509_certificate(cert_bytes).extensions.get_extension_for_class(x509.SubjectAlternativeName)
    assert names.value.get_values_for_type(x509.DNSName) == [f"streamhub-{HUB_ID}.local"]


def test_an_unreadable_or_mismatched_pair_is_replaced(tmp_path: Path) -> None:
    first = ensure_certificate(tmp_path / "a", HUB_ID)
    other = ensure_certificate(tmp_path / "b", HUB_ID)
    # Someone else's key beside this certificate: not a pair this hub can serve.
    first.key_path.write_bytes(other.key_path.read_bytes())
    replaced = ensure_certificate(tmp_path / "a", HUB_ID)
    assert replaced.sha256 not in (first.sha256, other.sha256)
    assert replaced.sha256 == file_sha256(replaced.cert_path)
    replaced.cert_path.write_text("not a certificate")
    assert ensure_certificate(tmp_path / "a", HUB_ID).sha256 != replaced.sha256


async def test_the_route_serves_the_app_with_the_certificate_it_reports(
    settings: AppSettings, container: Container
) -> None:
    async with running(settings, container) as api:
        told = (await api.get("/connections")).json()
        port, sha = told["https_port"], told["cert_sha256"]
        assert isinstance(port, int) and port > 0
        # The fingerprint the hub reports is the file's, and the file is what the listener shows.
        assert sha == file_sha256(settings.tls_dir / "hub.crt")
        assert await asyncio.to_thread(presented_sha256, port) == sha
        # A client that trusts exactly that certificate reaches the same app, and the same sign-in.
        pinned = ssl.create_default_context(cafile=str(settings.tls_dir / "hub.crt"))
        pinned.check_hostname = False
        async with httpx.AsyncClient(base_url=f"https://127.0.0.1:{port}", verify=pinned) as tls:
            health = await tls.get("/api/v1/health")
            assert health.status_code == 200 and health.json()["status"] == "ok"
            # Browsers remember HSTS by host name, whatever the port: never sent from this route.
            assert "strict-transport-security" not in health.headers
            assert (await tls.get("/api/v1/connections")).status_code == 401
            me = await tls.get("/api/v1/connections", headers=api.headers)
            assert me.status_code == 200 and me.json()["cert_sha256"] == sha
    # Stopped with the hub.
    assert container.home_https.connection_fields() == {"https_port": None, "cert_sha256": None}
    with pytest.raises(OSError):
        await asyncio.to_thread(socket.create_connection, ("127.0.0.1", port), 2)


async def test_a_restart_keeps_the_certificate(settings: AppSettings, container: Container) -> None:
    async with running(settings, container) as api:
        first = (await api.get("/connections")).json()["cert_sha256"]
    restarted = HomeHttps(settings, container.crypto.hub_id)
    app = create_app(settings, container=container, start_background=False)
    await restarted.start(app)
    try:
        assert restarted.connection_fields()["cert_sha256"] == first
    finally:
        await restarted.stop()


async def test_https_off_hides_the_route(settings: AppSettings, container: Container) -> None:
    off = settings.model_copy(update={"https_enabled": False})
    container.home_https = HomeHttps(off, container.crypto.hub_id)
    async with running(off, container) as api:
        told = (await api.get("/connections")).json()
        assert told["https_port"] is None and told["cert_sha256"] is None
        assert told["direct"] == [] and len(told["probe_key"]) == 64
    assert not off.tls_dir.exists()


async def test_a_taken_port_leaves_the_hub_running_without_the_route(
    settings: AppSettings, container: Container
) -> None:
    with socket.socket() as taken:
        taken.bind(("127.0.0.1", 0))
        taken.listen()
        busy = settings.model_copy(update={"https_port": taken.getsockname()[1]})
        container.home_https = HomeHttps(busy, container.crypto.hub_id)
        async with running(busy, container) as api:
            told = (await api.get("/connections")).json()
            assert told["https_port"] is None and told["cert_sha256"] is None


class Recorder:
    def __init__(self) -> None:
        self.adverts: list[HubAdvert] = []
        self.withdrawn = 0

    async def advertise(self, advert: HubAdvert) -> None:
        self.adverts.append(advert)

    async def withdraw(self) -> None:
        self.withdrawn += 1


async def test_the_route_is_advertised_while_it_is_up(settings: AppSettings, container: Container) -> None:
    recorder = Recorder()
    container.home_https = HomeHttps(settings, container.crypto.hub_id, advertiser=recorder)
    async with running(settings, container) as api:
        told = (await api.get("/connections")).json()
        [advert] = recorder.adverts
        assert advert.txt() == {
            "id": container.crypto.hub_id,
            "https_port": str(told["https_port"]),
            "sha256": told["cert_sha256"],
            "v": advert.version,
        }
        assert advert.instance_name == f"StreamHub {container.crypto.hub_id}._streamhub._tcp.local."
        assert recorder.withdrawn == 0
    assert recorder.withdrawn == 1


def test_the_hub_id_is_stable_and_not_the_probe_key(settings: AppSettings, container: Container) -> None:
    assert len(container.crypto.hub_id) == 16
    assert Crypto(settings.resolved_secret_key).hub_id == container.crypto.hub_id
    assert container.crypto.hub_id not in container.crypto.probe_key
