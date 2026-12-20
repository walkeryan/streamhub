"""Telling devices at home where the hub is: an mDNS (DNS-SD) advert of its pinned HTTPS route.

The advert says ``_streamhub._tcp`` with the HTTPS port, and in its TXT records the hub's id and the
certificate's SHA-256, so a client on the same network finds the hub without being told an address, and
knows the certificate to trust there before it connects. What it may then do is still the hub's to decide:
the advert grants nothing, and a client that is not signed in learns only that a hub is there.

The default advertiser does nothing. Sending mDNS needs a multicast responder (python-zeroconf, for one) that
this build does not include; an implementation of :class:`Advertiser` is the only piece that has to be added.
Multicast also has to reach the home network: a container on a bridge network (Docker's default, Unraid's
"bridge") keeps it inside, so discovery needs host networking there, or the ``direct_addresses`` setting.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Protocol

log = logging.getLogger(__name__)

SERVICE_TYPE = "_streamhub._tcp.local."


@dataclass(frozen=True)
class HubAdvert:
    hub_id: str
    https_port: int
    cert_sha256: str
    version: str

    @property
    def instance_name(self) -> str:
        return f"StreamHub {self.hub_id}.{SERVICE_TYPE}"

    @property
    def host_name(self) -> str:
        """The name in the certificate's subject alternative names, for a responder that also answers for it."""
        return f"streamhub-{self.hub_id}.local."

    def txt(self) -> dict[str, str]:
        """The TXT records: everything a client needs to connect to the route and check it is this hub."""
        return {"id": self.hub_id, "https_port": str(self.https_port), "sha256": self.cert_sha256, "v": self.version}


class Advertiser(Protocol):
    async def advertise(self, advert: HubAdvert) -> None:
        """Start answering for ``advert`` (or replace what was answered before)."""

    async def withdraw(self) -> None:
        """Stop answering, and say goodbye where the protocol has a way to."""


class NoAdvertiser:
    """No multicast responder in this build: nothing is sent, and clients use the addresses they are given."""

    async def advertise(self, advert: HubAdvert) -> None:
        log.info(
            "mDNS advertising is not available in this build; clients find the HTTPS route through the hub's "
            "own addresses instead",
            extra={"service": SERVICE_TYPE, "https_port": advert.https_port},
        )

    async def withdraw(self) -> None:
        return None
