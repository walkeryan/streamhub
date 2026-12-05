"""Renaming a person: oneself on PATCH /profiles/{id}, anyone in the household for a user manager.

The name is the one people see (Who's watching, the profile menu, Users); sign-in identities stay put.
"""

from __future__ import annotations

from sqlalchemy import select

from app.infra.models import AuditLog, Profile, User
from tests.conftest import Api
from tests.people import member, owner_id, set_user


async def names(api: Api, profile_id: str) -> tuple[str, str]:
    async with api.c.db.session() as s:
        profile = await s.get(Profile, profile_id)
        assert profile is not None and profile.user_id
        user = await s.get(User, profile.user_id)
        assert user is not None
        return profile.name, user.display_name


async def test_the_owner_renames_their_own_profile_everywhere_it_is_shown(api: Api) -> None:
    r = await api.patch(f"/profiles/{api.profile_id}", json={"name": "  Ryan   W  "})
    assert r.status_code == 200, r.text
    assert r.json()["name"] == "Ryan W"
    assert await names(api, api.profile_id) == ("Ryan W", "Ryan W")
    me = (await api.get("/auth/me")).json()
    assert me["user"]["display_name"] == "Ryan W"
    listed = {p["id"]: p["name"] for p in (await api.client.get("/api/v1/profiles")).json()}
    assert listed[api.profile_id] == "Ryan W"
    users = {u["id"]: u["display_name"] for u in (await api.get("/users")).json()}
    assert users[await owner_id(api)] == "Ryan W"
    async with api.c.db.session() as s:
        row = (await s.execute(select(AuditLog).where(AuditLog.action == "user.rename"))).scalar_one()
    assert row.detail == {"before": "Admin", "after": "Ryan W"}


async def test_a_member_renames_themselves_but_nobody_else(api: Api) -> None:
    sam = await member(api, "family", name="Sam")
    other = await member(api, "family", name="Alex")
    r = await sam.req("PATCH", f"/profiles/{sam.profile_id}", json={"name": "Samantha"})
    assert r.status_code == 200, r.text
    assert await names(api, sam.profile_id) == ("Samantha", "Samantha")
    # The member's session is unaffected by their own new name.
    assert (await sam.get("/auth/me")).json()["user"]["display_name"] == "Samantha"
    refused = await sam.req("PATCH", f"/profiles/{other.profile_id}", json={"name": "Hacked"})
    assert refused.status_code == 403
    refused = await sam.req("PATCH", f"/profiles/{api.profile_id}", json={"name": "Hacked"})
    assert refused.status_code == 403
    assert await names(api, other.profile_id) == ("Alex", "Alex")
    # A member does not reach the users API at all.
    assert (await sam.req("PATCH", f"/users/{other.id}", json={"name": "Hacked"})).status_code == 403


async def test_the_owner_renames_anyone_in_the_household(api: Api) -> None:
    kid = await member(api, "kid", name="Small")
    r = await api.patch(f"/profiles/{kid.profile_id}", json={"name": "Bigger"})
    assert r.status_code == 200, r.text
    assert await names(api, kid.profile_id) == ("Bigger", "Bigger")
    r = await api.patch(f"/users/{kid.id}", json={"name": " Biggest "})
    assert r.status_code == 200, r.text
    assert r.json()["display_name"] == "Biggest"
    assert await names(api, kid.profile_id) == ("Biggest", "Biggest")


async def test_validation_trims_limits_length_and_keeps_names_unique(api: Api) -> None:
    kid = await member(api, "kid", name="Small")
    for path in (f"/profiles/{api.profile_id}", f"/users/{await owner_id(api)}"):
        for bad in ("   ", "x" * 41):
            r = await api.patch(path, json={"name": bad})
            assert r.status_code in (400, 422), (path, bad, r.text)
        assert (await api.patch(path, json={"name": "x" * 40})).status_code == 200
        # Another person already goes by that name, whatever its case.
        taken = await api.patch(path, json={"name": "small"})
        assert taken.status_code == 409 and taken.json()["code"] == "name_taken", taken.text
    assert await names(api, kid.profile_id) == ("Small", "Small")
    # Changing only the case of one's own name is fine.
    assert (await api.patch(f"/profiles/{kid.profile_id}", json={"name": "SMALL"})).status_code == 200
    assert await names(api, kid.profile_id) == ("SMALL", "SMALL")


async def test_sending_the_unchanged_profile_back_never_trips_validation(api: Api) -> None:
    """The web app sends the whole profile with every change (a theme, languages): an old name that
    is now too long, or that someone else shares, must not block that."""
    kid = await member(api, "kid", name="Small")
    async with api.c.db.session() as s:
        profile = await s.get(Profile, kid.profile_id)
        assert profile is not None and profile.user_id
        profile.name = "Admin"
        user = await s.get(User, profile.user_id)
        assert user is not None
        user.display_name = "Admin"
        await s.commit()
    r = await kid.req("PATCH", f"/profiles/{kid.profile_id}", json={"name": "Admin", "theme_id": "midnight"})
    assert r.status_code == 200, r.text
    async with api.c.db.session() as s:
        assert not (await s.execute(select(AuditLog).where(AuditLog.action == "user.rename"))).first()


async def test_only_an_owner_renames_an_owner(api: Api) -> None:
    # A user manager who is not an owner.
    manager = await member(api, "family", name="Helper", grants=["users.manage"])
    r = await manager.req("PATCH", f"/profiles/{api.profile_id}", json={"name": "Not you"})
    assert r.status_code == 403 and r.json()["code"] == "owner_required", r.text
    assert await names(api, api.profile_id) == ("Admin", "Admin")
    # They still rename someone else, and themselves.
    kid = await member(api, "kid", name="Small")
    assert (await manager.req("PATCH", f"/profiles/{kid.profile_id}", json={"name": "Tiny"})).status_code == 200
    assert (await manager.req("PATCH", f"/profiles/{manager.profile_id}", json={"name": "Helps"})).status_code == 200


async def test_a_google_user_keeps_their_google_sign_in_when_renamed(api: Api) -> None:
    person = await member(api, "family", name="Pat")
    await set_user(api, person.id, kind="google", google_subject="google-sub-1", email="pat@example.test")
    r = await person.req("PATCH", f"/profiles/{person.profile_id}", json={"name": "Patricia"})
    assert r.status_code == 200, r.text
    async with api.c.db.session() as s:
        user = await s.get(User, person.id)
        assert user is not None
        assert (user.display_name, user.google_subject, user.email, user.kind) == (
            "Patricia",
            "google-sub-1",
            "pat@example.test",
            "google",
        )
