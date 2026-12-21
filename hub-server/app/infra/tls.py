"""The hub's own TLS certificate, for the pinned HTTPS home route (see ``services/home_https``).

Self-signed and made once, on the first start, in ``CONFIG_DIR/tls``: no authority vouches for a box on a
home network, so clients do not ask one. They are told the certificate's SHA-256 by the hub itself
(``GET /connections``, the mDNS advert) and trust that one certificate and nothing else. The fingerprint is
therefore the hub's identity on that route, and it changes only when these files are deleted.
"""

from __future__ import annotations

import datetime
import hashlib
import logging
import os
from dataclasses import dataclass
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

log = logging.getLogger(__name__)

CERT_FILE = "hub.crt"
KEY_FILE = "hub.key"
# Clients check the pin, not the dates; a long life only spares a client that also looks at them.
VALID_DAYS = 20 * 365


@dataclass(frozen=True)
class HubCertificate:
    cert_path: Path
    key_path: Path
    sha256: str  # of the certificate's DER encoding, 64 lower-case hex digits


def fingerprint(cert: x509.Certificate) -> str:
    """SHA-256 of the DER encoding: what a client hashes the leaf certificate it is shown to compare."""
    return hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()


def _load(cert_path: Path, key_path: Path) -> HubCertificate | None:
    """The certificate already on disk, if both files are there and belong together."""
    if not (cert_path.is_file() and key_path.is_file()):
        return None
    try:
        cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
        key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    except (ValueError, TypeError, OSError):
        return None
    if cert.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    ) != key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo):
        return None
    return HubCertificate(cert_path, key_path, fingerprint(cert))


def _write_private(path: Path, data: bytes) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)


def ensure_certificate(directory: Path, hub_id: str) -> HubCertificate:
    """The hub's certificate and key in ``directory``, made on the first call and read on every later one.

    A pair that cannot be read, or whose key is not the certificate's, is replaced: clients then learn the
    new fingerprint the next time they ask the hub, as they would after the files were deleted.
    """
    cert_path, key_path = directory / CERT_FILE, directory / KEY_FILE
    existing = _load(cert_path, key_path)
    if existing is not None:
        return existing
    if cert_path.exists() or key_path.exists():
        log.warning("The HTTPS certificate in %s is unreadable or does not match its key; making a new one", directory)
    directory.mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, f"StreamHub {hub_id}")])
    now = datetime.datetime.now(datetime.UTC)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=VALID_DAYS))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName(f"streamhub-{hub_id}.local")]), critical=False)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    # The key first: a certificate on disk without its key would be replaced at the next start anyway.
    _write_private(
        key_path,
        key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()),
    )
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    made = HubCertificate(cert_path, key_path, fingerprint(cert))
    log.info("Made the hub's HTTPS certificate", extra={"sha256": made.sha256})
    return made
