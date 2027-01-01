"""Server content policy: what a profile may see, enforced where rows are read. No inferred ages
or client-only gates.

Two regimes decide a profile's rule set. With ``CONTENT_POLICY_ENABLED`` (legacy, owner-PIN
regime) it is the policy stored on the profile, for every profile. Without it, the default, it
is derived from the user's effective limits (rating ceilings, unknown ratings), and the engine
only runs for a user those limits restrict. ``applies_to`` is the one question a caller asks.
"""

from __future__ import annotations

import asyncio
import json
import time
from collections.abc import AsyncIterator
from contextvars import ContextVar
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

from sqlalchemy import String, and_, case, cast, exists, func, literal, not_, or_, select
from sqlalchemy.dialects.sqlite import insert
from sqlalchemy.orm import with_loader_criteria

from app.infra.db import Database
from app.infra.models import (
    AgeClassification,
    Channel,
    OwnerCredential,
    Profile,
    Programme,
    Recording,
    RevokedSession,
    Role,
    Source,
    Title,
    User,
)
from app.services import classification as _classification
from app.services.classification import MOVIE_CODES, TV_CODES
from app.services.errors import Conflict, Forbidden, NotFound, ServiceError
from app.services.permissions import MOVIE_ORDER, TV_ORDER, Limits, effective_limits

TOP_KINDS = ("movie", "vod", "show", "series")
SHOW_KINDS = ("show", "series")
# Evidence older than this no longer proves a rating; the classification job refreshes it sooner.
EVIDENCE_FRESH = timedelta(days=7)

active_principal: ContextVar[Any] = ContextVar("content_principal", default=None)

active_policy: ContextVar[tuple[ContentPolicy, Profile] | None] = ContextVar("content_policy", default=None)

# Where ``ContentPolicy.profile`` leaves the user's effective limits on the row it returns.
_LIMITS = "_policy_limits"
# The subject keys a profile's ceiling admits and refuses, attached by ``profile`` for one request.
_KEYS = "_policy_keys"
# How long a built key set is kept up to date row by row before every row is judged again. Ratings
# the store writes and proof that gets too old are both followed exactly meanwhile; this is the net
# under anything that edits a row in place behind the store's back (nothing in the server does).
KEYS_TTL_S = 300.0
# More rewritten rows than this and judging every row again is the cheaper way.
JUDGE_ALONE_MAX = 2000
# How long a profile loaded for a request answers the later lookups of that same request.
REQUEST_REUSE_S = 2.0
# When ``ContentPolicy.profile`` loaded the row it returned (monotonic seconds).
_LOADED = "_policy_loaded_at"
# How long the built filter of one rule set is reused. It holds "now" (which programme is on air),
# so this is also how late a listing may notice that a channel's programme changed.
CRITERIA_TTL_S = 1.0


def restricts(limits: Limits) -> bool:
    """Do these limits keep any title from their user? A stream count alone does not."""
    return bool(limits.rating_ceiling_movie or limits.rating_ceiling_tv or not limits.allow_unrated)


def rating_key(principal: Any) -> tuple[str | None, str | None, bool] | None:
    """Part of any cache key for a listing computed under this principal's rating limits."""
    limits = getattr(principal, "limits", None)
    if limits is None:
        return None
    return limits.rating_ceiling_movie, limits.rating_ceiling_tv, limits.allow_unrated


@dataclass(frozen=True, slots=True)
class _KeySet:
    """What one rule set admits and refuses, and what that answer was worked out from."""

    built: float  # when every row was last judged (monotonic seconds)
    changes: int  # the store's write counter it is up to date with
    count: int  # the rows in the table then
    newest: datetime | None  # and the newest observation among them
    judged_at: datetime  # the "now" its freshness test last ran with
    next_aging: datetime | None  # when the next proof gets too old to count
    admitted: frozenset[str]
    refused: frozenset[str]
    admitted_json: str
    refused_json: str


def _same_keys(a: Any, b: Any) -> bool:
    """Are two attached key sets the very same build? (``_attach_keys`` hands out the same two strings.)"""
    if a is None or b is None:
        return a is b
    return a[0] is b[0] and a[1] is b[1]


def _up_to(order: tuple[str, ...], ceiling: str | None) -> list[str]:
    return list(order[: order.index(ceiling) + 1]) if ceiling in order else list(order)


class ContentPolicy:
    def __init__(self, db: Database, settings: Any) -> None:
        self.db, self.settings = db, settings
        self.owner_pin: Any = None
        # rule signature -> what it admits and refuses
        self._keys: dict[tuple[Any, ...], _KeySet] = {}
        # rule signature -> the lock one request holds while it works that out (and the loop it is for)
        self._locks: dict[tuple[Any, ...], tuple[Any, asyncio.Lock]] = {}
        # rule signature -> (built at, the key set it was built from, the filter's loader options)
        self._criteria: dict[tuple[Any, ...], tuple[float, Any, tuple[Any, ...]]] = {}

    @property
    def enabled(self) -> bool:
        """The legacy owner-PIN regime. Not "is anything filtered": ask ``applies_to`` for that."""
        return bool(self.settings.content_policy_enabled)

    def applies_to(self, principal: Any) -> bool:
        """Does the engine run for this caller's requests?

        Under the legacy flag, for everyone (each stored policy then decides what it filters).
        Otherwise only for a user whose own limits restrict them, as loaded for this request.
        """
        if self.enabled:
            return True
        limits = getattr(principal, "limits", None)
        return limits is not None and restricts(limits)

    async def profile(self, profile_id: str, limits: Limits | None = None) -> Profile:
        """The profile with its user's effective limits attached, ready for ``values``.

        ``limits`` skips the lookup for a caller that already validated them this request.
        A profile no user owns yet has nothing to derive a ceiling from.

        A request loads its caller's profile once (``acting_as``) and then asks again for every
        reference it checks and every payload it filters: four queries each time, for an answer
        that cannot have changed. Those lookups get the request's own row while it is fresh. A
        scope that stays open for long (a recording) outlives ``REQUEST_REUSE_S`` and is read anew.
        """
        if limits is None:
            active = active_policy.get()
            held = active[1] if active is not None else None
            loaded = getattr(held, _LOADED, None)
            fresh = loaded is not None and time.monotonic() - loaded < REQUEST_REUSE_S
            if held is not None and held.id == profile_id and fresh:
                return held
        async with self.db.session() as session:
            row = await session.get(Profile, profile_id)
            if row is None:
                raise NotFound("profile not found")
            if limits is None and row.user_id and not self.enabled:
                user = await session.get(User, row.user_id)
                role = await session.get(Role, user.role_id) if user is not None and user.role_id else None
                if user is not None and role is not None:
                    limits = effective_limits(role.limits or {}, user.limits or {})
        setattr(row, _LIMITS, limits)
        if self.restricts(row):
            await self._attach_keys(row)
        setattr(row, _LOADED, time.monotonic())
        return row

    async def _attach_keys(self, profile: Profile) -> None:
        """Work out once which titles this profile's ceiling admits and refuses, and attach them.

        The rating clause would otherwise rebuild the same set inside every query: a subquery that
        parses the JSON evidence of every classification row, tens of thousands of them, for each of
        the thirty or so queries a page makes. The set depends only on the rules and the
        classifications, so it is held per rule set and kept up to date: a rating that is written
        (counted by the store, and noticed in the table itself) or a proof that gets too old has its
        own row judged again, and the answer for every other row stands. Every row is judged again
        when the table changed in a way that does not tell which rows (see ``_rewritten``), and
        each ``KEYS_TTL_S`` in any case: a row edited in place by anything but the store is picked
        up then.

        One request at a time works this out for a rule set. A screen asks a dozen things at once,
        and the background job rewrites a rating every two seconds: each of those requests used to
        read every row for itself, which took the whole server with it for half a minute.
        """
        signature = self._signature(profile)
        reset = active_policy.set(None)
        try:
            held = await self._current(signature)
            if held is None:
                async with self._building(signature):  # waiting here holds no database connection
                    held = await self._current(signature)  # the request ahead may have done the work
                    if held is None:
                        held = await self._bring_up_to_date(signature, profile)
        finally:
            active_policy.reset(reset)
        setattr(profile, _KEYS, (held.admitted_json, held.refused_json))

    def _building(self, signature: tuple[Any, ...]) -> asyncio.Lock:
        loop = asyncio.get_running_loop()
        held = self._locks.get(signature)
        if held is None or held[0] is not loop:
            if len(self._locks) >= 64:
                self._locks.clear()
            held = (loop, asyncio.Lock())
            self._locks[signature] = held
        return held[1]

    @staticmethod
    async def _stamp(session: Any) -> tuple[int, datetime | None]:
        """How many classifications there are and the newest observation: both read from an index."""
        count, newest = (await session.execute(select(func.count(), func.max(AgeClassification.observed_at)))).one()
        return int(count or 0), newest

    async def _current(self, signature: tuple[Any, ...]) -> _KeySet | None:
        """The held key set of a rule set, when nothing it was worked out from has changed since."""
        held = self._keys.get(signature)
        if held is None or time.monotonic() - held.built >= KEYS_TTL_S:
            return None
        if held.next_aging is not None and datetime.now(UTC) >= held.next_aging:
            return None
        async with self.db.session() as session:
            count, newest = await self._stamp(session)
        if (_classification.CHANGES[0], count, newest) != (held.changes, held.count, held.newest):
            return None
        return held

    async def _bring_up_to_date(self, signature: tuple[Any, ...], profile: Profile) -> _KeySet:
        held = self._keys.get(signature)
        now = datetime.now(UTC)
        # Read together, with no await between: the counter and the log agree. A rating written while
        # the rows are read has a higher number, so its row is judged again the next time.
        changes, written = _classification.CHANGES[0], list(_classification.CHANGED)
        at = AgeClassification.observed_at
        async with self.db.session() as session:
            count, newest = await self._stamp(session)
            keys = None
            if held is not None:
                keys = await self._rewritten(session, held, changes, written, count, newest, now)
            admitted: frozenset[str] | set[str]
            refused: frozenset[str] | set[str]
            if held is None or keys is None:
                admitted, refused = await self._judge(session, profile, now, None)
                built = time.monotonic()
            else:
                again = await self._judge(session, profile, now, keys) if keys else (set(), set())
                admitted, refused = (held.admitted - keys) | again[0], (held.refused - keys) | again[1]
                built = held.built
            oldest_fresh = (await session.execute(select(func.min(at)).where(at >= now - EVIDENCE_FRESH))).scalar()
        if held is not None and admitted == held.admitted and refused == held.refused:
            # The same answer keeps the same two strings: the built filter (and SQLite's plan for it) stand.
            admitted_json, refused_json = held.admitted_json, held.refused_json
        else:
            admitted_json, refused_json = json.dumps(sorted(admitted)), json.dumps(sorted(refused))
        current = _KeySet(
            built=built,
            changes=changes,
            count=count,
            newest=newest,
            judged_at=now,
            next_aging=oldest_fresh + EVIDENCE_FRESH if oldest_fresh is not None else None,
            admitted=frozenset(admitted),
            refused=frozenset(refused),
            admitted_json=admitted_json,
            refused_json=refused_json,
        )
        if len(self._keys) >= 64:
            self._keys.clear()
        self._keys[signature] = current
        return current

    @staticmethod
    async def _rewritten(
        session: Any,
        held: _KeySet,
        changes: int,
        written: list[tuple[int, str, bool]],
        count: int,
        newest: datetime | None,
        now: datetime,
    ) -> set[str] | None:
        """The rows to judge again since ``held`` was brought up to date. None: judge every row.

        Rows the store wrote are in its log. Rows written any other way show as observations newer
        than the newest one held, and proof that got too old since is found by its date. Every row
        is judged when the set is past ``KEYS_TTL_S``, when the log no longer reaches back, and when
        the table does not add up: rows came or went that the log does not account for, or the
        newest observation moved back.
        """
        if time.monotonic() - held.built >= KEYS_TTL_S:
            return None
        if held.newest is None or newest is None or newest < held.newest:
            return None
        keys: set[str] = set()
        added = 0
        if changes != held.changes:
            if not written or written[0][0] > held.changes + 1:
                return None
            for number, key, new in written:
                if held.changes < number <= changes:
                    keys.add(key)
                    added += new
        if count != held.count + added:
            return None
        at = AgeClassification.observed_at
        aged = and_(at >= held.judged_at - EVIDENCE_FRESH, at < now - EVIDENCE_FRESH)
        rows = await session.execute(select(AgeClassification.subject_key).where(or_(at > held.newest, aged)))
        keys.update(rows.scalars())
        return keys if len(keys) <= JUDGE_ALONE_MAX else None

    async def _judge(
        self, session: Any, profile: Profile, now: datetime, keys: set[str] | None
    ) -> tuple[set[str], set[str]]:
        """The classified titles the profile's ceiling admits and those it refuses: of ``keys``, or of all.

        Two queries, not one that answers both: each stops reading a row at its first failed test.
        """
        admits = select(AgeClassification.subject_key).where(*self._proven(profile, now))
        refuses = select(AgeClassification.subject_key).where(
            *self._typed(), self.above_clause(AgeClassification.evidence, profile)
        )
        if keys is None:
            admitted = set((await session.execute(admits)).scalars())
            return admitted, set((await session.execute(refuses)).scalars())
        wanted = sorted(keys)
        admitted, refused = set(), set()
        for i in range(0, len(wanted), 500):
            these = AgeClassification.subject_key.in_(wanted[i : i + 500])
            admitted.update((await session.execute(admits.where(these))).scalars())
            refused.update((await session.execute(refuses.where(these))).scalars())
        return admitted, refused

    @staticmethod
    def _listed(keys_json: str) -> Any:
        """The keys of a JSON array as a one-column subquery: one bound value, however many keys."""
        listed = func.json_each(literal(keys_json)).table_valued("value")
        return select(listed.c.value)

    async def scope(self, profile_id: str) -> tuple[ContentPolicy, Profile] | None:
        """What to set ``active_policy`` to for work done on a profile's behalf outside a request."""
        profile = await self.profile(profile_id)
        return (self, profile) if self.restricts(profile) else None

    def values(self, profile: Profile) -> dict[str, Any]:
        """The rule set for a profile: whether it is restricted and which rating codes it admits."""
        if self.enabled:
            stored = profile.content_policy or {}
            return {
                "restricted": bool(stored.get("restricted", profile.kids and not profile.is_admin)),
                "allowed_movie_codes": list(stored.get("allowed_movie_codes", [])),
                "allowed_tv_codes": list(stored.get("allowed_tv_codes", [])),
                "allow_unknown": False,
            }
        limits: Limits | None = getattr(profile, _LIMITS, None)
        if limits is None or not restricts(limits):
            return {
                "restricted": False,
                "allowed_movie_codes": list(MOVIE_ORDER),
                "allowed_tv_codes": list(TV_ORDER),
                "allow_unknown": True,
            }
        return {
            "restricted": True,
            "allowed_movie_codes": _up_to(MOVIE_ORDER, limits.rating_ceiling_movie),
            "allowed_tv_codes": _up_to(TV_ORDER, limits.rating_ceiling_tv),
            "allow_unknown": limits.allow_unrated,
        }

    def is_restricted(self, profile: Profile) -> bool:
        """Legacy regime only: a profile the owner PIN stands guard over. Never true without the flag."""
        return self.enabled and self.values(profile)["restricted"]

    def restricts(self, profile: Profile) -> bool:
        """Does the engine filter anything for this profile (loaded by ``profile``), in either regime?"""
        return bool(self.values(profile)["restricted"])

    def _records(self, evidence: Any, profile: Profile) -> tuple[Any, Any, Any]:
        """One evidence document's records, the "known US rating" test and the "admitted code" test."""
        values = self.values(profile)
        records = func.json_each(evidence, "$.records").table_valued("value")
        code, system = func.json_extract(records.c.value, "$.code"), func.json_extract(records.c.value, "$.system")
        allowed = or_(
            and_(system == "US-MPA", code.in_(values["allowed_movie_codes"])),
            and_(system == "US-TVPG", code.in_(values["allowed_tv_codes"])),
        )
        known = and_(
            func.json_extract(records.c.value, "$.country") == "US",
            func.json_extract(records.c.value, "$.status") == "known",
        )
        return records, known, allowed

    def evidence_clause(self, evidence: Any, profile: Profile) -> Any:
        """Proven within the ceiling: one known US rating, and it is an admitted one."""
        records, known, allowed = self._records(evidence, profile)
        return and_(
            func.json_extract(evidence, "$.status") == "known",
            func.json_extract(evidence, "$.assessment_region") == "US",
            exists(select(1).select_from(records).where(known, allowed)),
            ~exists(select(1).select_from(records).where(known, ~allowed)),
        )

    def above_clause(self, evidence: Any, profile: Profile) -> Any:
        """Rated above the ceiling: any known US rating that is not admitted, however old or contested."""
        records, known, allowed = self._records(evidence, profile)
        return exists(select(1).select_from(records).where(known, ~allowed))

    def programme_clause(self, evidence: Any, profile: Profile) -> Any:
        if self.values(profile)["allow_unknown"]:
            return not_(self.above_clause(evidence, profile))
        return and_(
            self.evidence_clause(evidence, profile),
            func.json_extract(evidence, "$.scope") == "programme",
            func.json_extract(evidence, "$.provider") == "xmltv",
        )

    @staticmethod
    def _subject(cols: Any) -> Any:
        """The classification key of a movie or show row (``cols``: the entity or a table alias's columns)."""
        mt = case((cols.kind.in_(("movie", "vod")), "movie"), else_="tv")
        return literal("tmdb:") + mt + ":" + cast(cols.tmdb_id, String)

    @staticmethod
    def _typed() -> list[Any]:
        """Classification rows that are what their key says: TMDB's, for that movie or that series."""
        return [
            AgeClassification.provider == "tmdb",
            func.json_extract(AgeClassification.evidence, "$.subject_key") == AgeClassification.subject_key,
            or_(
                and_(
                    AgeClassification.subject_key.like("tmdb:movie:%"),
                    func.json_extract(AgeClassification.evidence, "$.scope") == "movie",
                ),
                and_(
                    AgeClassification.subject_key.like("tmdb:tv:%"),
                    func.json_extract(AgeClassification.evidence, "$.scope") == "series",
                ),
            ),
        ]

    def _proven(self, profile: Profile, now: datetime | None = None) -> list[Any]:
        return [
            *self._typed(),
            AgeClassification.observed_at >= (now or datetime.now(UTC)) - EVIDENCE_FRESH,
            self.evidence_clause(AgeClassification.evidence, profile),
        ]

    def _admitted(self, cols: Any, profile: Profile) -> Any:
        """A movie or show row with fresh proof that it is within the ceiling."""
        keys = getattr(profile, _KEYS, None)
        if keys is not None:
            return and_(cols.tmdb_id > 0, self._subject(cols).in_(self._listed(keys[0])))
        return and_(
            cols.tmdb_id > 0,
            self._subject(cols).in_(select(AgeClassification.subject_key).where(*self._proven(profile))),
        )

    def _refused(self, cols: Any, profile: Profile) -> Any:
        """A movie or show row marked adult, or known to be rated above the ceiling."""
        keys = getattr(profile, _KEYS, None)
        if keys is not None:
            # Like the subquery below, a row without a TMDB id matches nothing: false, never NULL.
            rated = func.coalesce(self._subject(cols).in_(self._listed(keys[1])), False)
            return or_(cols.adult.is_(True), rated)
        rated_above = exists(
            select(1).where(
                AgeClassification.subject_key == self._subject(cols),
                *self._typed(),
                self.above_clause(AgeClassification.evidence, profile),
            )
        )
        # A row without a TMDB id has no key, so nothing matches: unknown, never NULL.
        return or_(cols.adult.is_(True), rated_above)

    def title_clause(self, profile: Profile, title: Any = Title) -> Any:
        if self.enabled:
            # Episode/season IDs are different namespaces. Without explicit episode
            # classification, restricted playback stays unknown rather than inheriting.
            return and_(title.kind.in_(TOP_KINDS), self._admitted(title, profile))
        # Limits regime. A season or episode is judged by its show, one or two rows up; plain
        # table aliases, so the scope this clause is part of is not applied to them in turn.
        parent, grand = Title.__table__.alias("policy_parent"), Title.__table__.alias("policy_show")

        def above(child: Any, row: Any) -> Any:
            return and_(row.c.source_id == child.source_id, row.c.ext_id == child.parent_ext_id)

        def shows(test: Any) -> Any:
            direct = exists(
                select(1).select_from(parent).where(above(title, parent), parent.c.kind.in_(SHOW_KINDS), test(parent.c))
            )
            via_season = exists(
                select(1)
                .select_from(parent.join(grand, above(parent.c, grand)))
                .where(above(title, parent), parent.c.kind == "season", grand.c.kind.in_(SHOW_KINDS), test(grand.c))
            )
            return or_(direct, via_season)

        top = title.kind.in_(TOP_KINDS)
        if self.values(profile)["allow_unknown"]:
            # Everything but what is known to be over the ceiling. An unmatched episode is unknown.
            own = not_(self._refused(title, profile))
            inherited = not_(shows(lambda cols: self._refused(cols, profile)))
        else:
            own = self._admitted(title, profile)
            inherited = shows(lambda cols: and_(cols.adult.is_not(True), self._admitted(cols, profile)))
        # Marked adult is over every ceiling, whatever a rating says.
        return and_(title.adult.is_not(True), or_(and_(top, own), and_(not_(top), inherited)))

    def channel_clause(self, profile: Profile, channel: Any = Channel, at: datetime | None = None) -> Any:
        p = Programme.__table__.alias("policy_airing")
        at = at or datetime.now(UTC)
        current = and_(p.c.feed == channel.source_id, p.c.epg_channel == channel.epg_id, p.c.start <= at, p.c.stop > at)
        allowed = self.programme_clause(p.c.age_evidence, profile)
        nothing_refused = ~exists(select(1).select_from(p).where(current, not_(func.coalesce(allowed, False))))
        if self.values(profile)["allow_unknown"]:
            # No guide, or a guide that does not say: unknown, and unknown is admitted here.
            return nothing_refused
        return and_(exists(select(1).select_from(p).where(current, allowed)), nothing_refused)

    def _signature(self, profile: Profile) -> tuple[Any, ...]:
        """What a profile's filter depends on besides the classifications: the rule set alone."""
        values = self.values(profile)
        return (
            self.enabled,
            tuple(values["allowed_movie_codes"]),
            tuple(values["allowed_tv_codes"]),
            bool(values["allow_unknown"]),
        )

    def _loader_criteria(self, profile: Profile) -> tuple[Any, ...]:
        """The filter for a profile's rule set, built once and reused for ``CRITERIA_TTL_S``.

        Every query made for a restricted profile carries these three clauses, and a page makes
        hundreds of queries. Building them is pure Python work (some ten milliseconds a query) that
        holds up every other request meanwhile, so one build serves every query and every profile
        with the same rules until the key set changes or the clock in the channel clause is stale.
        """
        signature = self._signature(profile)
        keys = getattr(profile, _KEYS, None)
        now = time.monotonic()
        held = self._criteria.get(signature)
        if held is None or not _same_keys(held[1], keys) or now - held[0] >= CRITERIA_TTL_S:
            built = (
                with_loader_criteria(Title, self.title_clause(profile), include_aliases=True),
                with_loader_criteria(Channel, self.channel_clause(profile), include_aliases=True),
                with_loader_criteria(
                    Programme, self.programme_clause(Programme.age_evidence, profile), include_aliases=True
                ),
            )
            if len(self._criteria) >= 64:
                self._criteria.clear()
            held = (now, keys, built)
            self._criteria[signature] = held
        return held[2]

    def scope_statement(self, statement: Any, profile: Profile) -> Any:
        if not self.restricts(profile):
            return statement
        return statement.options(*self._loader_criteria(profile))

    async def allowed_refs(
        self, profile_id: str, refs: list[str], at: datetime | None = None, *, proven: bool = False
    ) -> set[str]:
        """Which of ``refs`` the profile may see. ``proven`` admits a ``tmdb:`` id only on fresh
        evidence, even for a profile that is allowed unknown ratings: for titles that are only
        metadata so far, "not looked up yet" is not the same as "has no rating"."""
        profile = await self.profile(profile_id)
        if not self.restricts(profile):
            return set(refs)
        allowed: set[str] = set()
        canonical, programmes, recordings = [], [], []
        libraries: dict[str, list[str]] = {}
        channels: dict[str, list[str]] = {}
        for ref in set(refs):
            parts = ref.split(":", 2)
            if len(parts) == 3 and parts[0] == "tmdb" and parts[1] in {"movie", "tv"} and parts[2].isdigit():
                canonical.append(ref)
            elif len(parts) == 3 and parts[0] == "tmdb" and parts[1] in {"person", "company"} and parts[2].isdigit():
                # A cast member or a studio is not something to watch: the titles it lists are judged one by one.
                allowed.add(ref)
            elif len(parts) == 3 and parts[0] in {"lib", "ch"}:
                (libraries if parts[0] == "lib" else channels).setdefault(parts[1], []).append(parts[2])
            elif len(parts) == 2 and parts[0] == "prog" and parts[1].isdigit():
                programmes.append(int(parts[1]))
            elif len(parts) == 2 and parts[0] == "rec" and not self.enabled:
                # Under the legacy flag a restricted profile plays no recording at all, as before.
                recordings.append(parts[1])
        reset = active_policy.set(None)
        try:
            async with self.db.session() as session:
                if canonical:
                    allowed.update(await self._canonical(session, profile, canonical, proven))
                for source, ext_ids in libraries.items():
                    hits = (
                        await session.execute(
                            select(Title.ext_id).where(
                                Title.source_id == source, Title.ext_id.in_(ext_ids), self.title_clause(profile)
                            )
                        )
                    ).scalars()
                    allowed.update(f"lib:{source}:{ext}" for ext in hits)
                for source, ext_ids in channels.items():
                    hits = (
                        await session.execute(
                            select(Channel.ext_id).where(
                                Channel.source_id == source,
                                Channel.ext_id.in_(ext_ids),
                                self.channel_clause(profile, at=at),
                            )
                        )
                    ).scalars()
                    allowed.update(f"ch:{source}:{ext}" for ext in hits)
                if programmes:
                    programme_hits = (
                        await session.execute(
                            select(Programme.id).where(
                                Programme.id.in_(programmes), self.programme_clause(Programme.age_evidence, profile)
                            )
                        )
                    ).scalars()
                    allowed.update(f"prog:{pk}" for pk in programme_hits)
                if recordings:
                    # A recording is its programme: judged by the evidence it kept of it.
                    recorded = (
                        await session.execute(
                            select(Recording.id).where(
                                Recording.id.in_(recordings), self.programme_clause(Recording.age_evidence, profile)
                            )
                        )
                    ).scalars()
                    allowed.update(f"rec:{rid}" for rid in recorded)
        finally:
            active_policy.reset(reset)
        return allowed

    async def _canonical(self, session: Any, profile: Profile, refs: list[str], proven: bool = False) -> set[str]:
        """Which ``tmdb:`` ids the profile's rule set admits."""
        keys = select(AgeClassification.subject_key).where(AgeClassification.subject_key.in_(refs))
        if self.enabled or proven or not self.values(profile)["allow_unknown"]:
            found = set((await session.execute(keys.where(*self._proven(profile)))).scalars())
            if self.enabled:
                return found
        else:
            above = keys.where(*self._typed(), self.above_clause(AgeClassification.evidence, profile))
            found = set(refs) - set((await session.execute(above)).scalars())
        if not found:
            return found
        # A title the catalog marks adult is over every ceiling under its canonical id too.
        rows = await session.execute(
            select(Title.kind, Title.tmdb_id).where(
                Title.adult.is_(True),
                Title.kind.in_(TOP_KINDS),
                Title.tmdb_id.in_({int(ref.rsplit(":", 1)[1]) for ref in found}),
            )
        )
        adult = {f"tmdb:{'movie' if kind in ('movie', 'vod') else 'tv'}:{tmdb}" for kind, tmdb in rows.all()}
        return found - adult

    async def require(self, profile_id: str, ref: str, at: datetime | None = None) -> None:
        if ref not in await self.allowed_refs(profile_id, [ref], at=at):
            raise Forbidden("This content is blocked for the current profile.", code="content_restricted")

    async def filter_payload(self, profile_id: str, payload: Any) -> Any:
        profile = await self.profile(profile_id)
        if not self.restricts(profile):
            return payload
        refs: set[str] = set()

        def collect(value: Any) -> None:
            if isinstance(value, list):
                for item in value:
                    collect(item)
            elif isinstance(value, dict):
                for field in ("id", "programme_id", "channel_id"):
                    ref = value.get(field)
                    if isinstance(ref, str) and ref.startswith(("tmdb:", "lib:", "ch:", "prog:")):
                        refs.add(ref)
                for item in value.values():
                    collect(item)

        collect(payload)
        allowed = await self.allowed_refs(profile_id, list(refs))

        def clean(value: Any) -> Any:
            if isinstance(value, list):
                return [item for entry in value if (item := clean(entry)) is not None]
            if not isinstance(value, dict):
                return value
            identity = value.get("programme_id") or value.get("id")
            if isinstance(identity, str) and identity in refs and identity not in allowed:
                return None
            if "channel_id" in value and not value.get("programme_id") and value["channel_id"] not in allowed:
                return None
            result = {key: clean(item) for key, item in value.items()}
            if "feeds" in result and not result["feeds"]:
                return None
            # Metadata discovery can have unavailable titles absent from the local
            # catalog; filter those here after SQL scoping of stored rows.
            if "results" in result:
                result["play_here"] = [x for x in result["results"] if any(s["playable_in_app"] for s in x["sources"])]
                result["open_in_app"] = [
                    x for x in result["results"] if x["sources"] and not any(s["playable_in_app"] for s in x["sources"])
                ]
                # A search says how many each section found: what was left out is not counted.
                sections = result.get("sections")
                for name, field in (("titles", "results"), ("channels", "channels"), ("programmes", "programmes")):
                    if isinstance(sections, dict) and name in sections and isinstance(value.get(field), list):
                        removed = len(value[field]) - len(result[field])
                        sections[name]["count"] = max(len(result[field]), sections[name]["count"] - removed)
            return result

        return clean(payload)

    async def update(
        self, profile_id: str, data: dict[str, Any], *, authorization: dict[str, Any] | None = None
    ) -> Profile:
        if not self.enabled:
            raise Conflict("Content policy is disabled", code="content_policy_disabled")
        if self.owner_pin is None or not await self.owner_pin.configured():
            raise Conflict("Set up the owner PIN before changing parental policy", code="owner_pin_setup_required")
        if (
            data.get("allow_unknown")
            or set(data.get("allowed_movie_codes", [])) - MOVIE_CODES
            or set(data.get("allowed_tv_codes", [])) - TV_CODES
        ):
            raise ServiceError(
                "Unknown content must stay blocked; use recognized US classification codes",
                code="invalid_content_policy",
            )
        async with self.db.session() as session:
            if authorization is not None:
                a = authorization
                marker = "action:" + str(a["jti"])
                live = select(literal(marker), literal(datetime.now(UTC) + timedelta(days=1))).where(
                    select(Profile.id)
                    .where(
                        Profile.id == a["sub"],
                        Profile.token_version == a["ver"],
                        Profile.is_admin.is_(True),
                        func.coalesce(func.json_extract(Profile.content_policy, "$.restricted"), False).is_(False),
                    )
                    .exists(),
                    ~select(RevokedSession.session_id)
                    .where(RevokedSession.session_id.in_([str(a["sid"]), marker]))
                    .exists(),
                    select(Profile.id)
                    .where(Profile.id == profile_id, Profile.token_version == a["target_ver"])
                    .exists(),
                    select(OwnerCredential.id)
                    .where(
                        OwnerCredential.id == 1,
                        OwnerCredential.credential_version == a["opv"],
                        OwnerCredential.password_hash.is_not(None),
                    )
                    .exists(),
                    literal(a["target"]) == profile_id,
                    literal(a["action"]) == "content_policy",
                    literal(a["exp"]) > datetime.now(UTC).timestamp(),
                )
                claimed = await session.execute(
                    insert(RevokedSession)
                    .from_select(["session_id", "expires_at"], live)
                    .on_conflict_do_nothing()
                    .returning(RevokedSession.session_id)
                )
                if claimed.scalar_one_or_none() is None:
                    raise Forbidden("Owner policy approval expired or already used", code="owner_pin_invalid")
            profile = await session.get(Profile, profile_id)
            if profile is None:
                raise NotFound("profile not found")
            if profile.is_admin and data.get("restricted"):
                raise ServiceError(
                    "Use a separate restricted profile; the owner profile cannot be restricted.",
                    code="invalid_content_policy",
                )
            profile.content_policy = {
                "restricted": bool(data.get("restricted")),
                "allowed_movie_codes": sorted(set(data.get("allowed_movie_codes", []))),
                "allowed_tv_codes": sorted(set(data.get("allowed_tv_codes", []))),
                "allow_unknown": False,
            }
            profile.token_version += 1
            await session.commit()
        return profile

    async def require_channel_interval(self, profile_id: str, ref: str, start: datetime, stop: datetime) -> None:
        profile = await self.profile(profile_id)
        if not self.restricts(profile):
            return
        parts = ref.split(":", 2)
        if len(parts) != 3 or parts[0] != "ch" or stop <= start or stop - start > timedelta(days=1):
            raise Forbidden("Unverified programme interval", code="content_restricted")
        reset = active_policy.set(None)
        try:
            async with self.db.session() as session:
                channel = (
                    await session.execute(
                        select(Channel).where(Channel.source_id == parts[1], Channel.ext_id == parts[2])
                    )
                ).scalar_one_or_none()
                if channel is None:
                    raise Forbidden("Unknown channel", code="content_restricted")
                rows = (
                    await session.execute(
                        select(
                            Programme.start,
                            Programme.stop,
                            self.programme_clause(Programme.age_evidence, profile).label("allowed"),
                        )
                        .where(
                            Programme.feed == channel.source_id,
                            Programme.epg_channel == channel.epg_id,
                            Programme.start < stop,
                            Programme.stop > start,
                        )
                        .order_by(Programme.start)
                        .limit(1001)
                    )
                ).all()
        finally:
            active_policy.reset(reset)
        cursor = start
        if self.values(profile)["allow_unknown"]:
            # Gaps and unrated programmes are unknown, which this profile is allowed; only a
            # programme known to be over the ceiling closes the interval.
            if len(rows) > 1000 or any(not allowed for _, _, allowed in rows):
                raise Forbidden("Programme interval is restricted", code="content_restricted")
            return
        if not rows or len(rows) > 1000:
            raise Forbidden("Programme coverage unavailable", code="content_restricted")
        for begins, ends, allowed in rows:
            if not allowed or begins > cursor:
                raise Forbidden("Programme interval is restricted or unknown", code="content_restricted")
            cursor = max(cursor, ends)
        if cursor < stop:
            raise Forbidden("Programme coverage incomplete", code="content_restricted")

    async def _governs(self, profile_id: str) -> bool:
        """Is a grant held by this profile subject to the engine right now?"""
        if self.enabled:
            return True
        try:
            return self.restricts(await self.profile(profile_id))
        except NotFound:
            return False  # nobody to restrict; the session check refuses a grant for a removed profile

    async def require_grant(self, grant: Any, auth: Any) -> None:
        if not await self._governs(grant.profile_id):
            return
        if not grant.content_ref or not grant.session_id or grant.profile_version is None:
            raise Forbidden("Start playback again with the current profile", code="content_restricted")
        await auth.session_valid(grant.profile_id, grant.profile_version, grant.session_id)
        async with self.db.session() as session:
            source = await session.get(Source, grant.source_id)
        if source is None or not source.enabled:
            raise Forbidden("Source unavailable", code="content_restricted")
        if grant.policy_at and grant.policy_until and grant.content_ref.startswith("ch:"):
            await self.require_channel_interval(
                grant.profile_id,
                grant.content_ref,
                datetime.fromisoformat(grant.policy_at),
                datetime.fromisoformat(grant.policy_until),
            )
        else:
            await self.require(grant.profile_id, grant.content_ref)

    async def guard_stream(self, grant: Any, auth: Any, stream: AsyncIterator[bytes]) -> AsyncIterator[bytes]:
        last_check = 0.0
        try:
            async for chunk in stream:
                if time.monotonic() - last_check >= 1:
                    await self.require_grant(grant, auth)
                    last_check = time.monotonic()
                yield chunk
        finally:
            close = getattr(stream, "aclose", None)
            if close is not None:
                await close()

    async def require_segment(self, grant: Any, auth: Any, path: Path, manifest: Path) -> None:
        await self.require_grant(grant, auth)
        if not grant.live or not grant.content_ref or not grant.content_ref.startswith("ch:"):
            return
        try:
            profile = await self.profile(grant.profile_id)
        except NotFound:
            return
        if not self.restricts(profile):
            return
        # A signed channel grant is not permission for every programme carried
        # by the channel. Bind each segment to its actual wall-clock interval.
        cursor = None
        duration = None
        try:
            text = manifest.read_text()
            if len(text) > 2_000_000:
                raise ValueError("manifest too large")
            for line in text.splitlines():
                if line.startswith("#EXT-X-PROGRAM-DATE-TIME:"):
                    cursor = datetime.fromisoformat(line.split(":", 1)[1].replace("Z", "+00:00"))
                elif line.startswith("#EXTINF:"):
                    duration = float(line.split(":", 1)[1].split(",", 1)[0])
                elif line and not line.startswith("#"):
                    if cursor is None or duration is None or duration <= 0 or duration > 120:
                        raise ValueError("missing segment interval")
                    ends = cursor + timedelta(seconds=duration)
                    if Path(line).name == path.name:
                        if ends > datetime.now(UTC) + timedelta(seconds=2):
                            raise ValueError("future segment")
                        await self.require_channel_interval(grant.profile_id, grant.content_ref, cursor, ends)
                        return
                    cursor, duration = ends, None
        except (OSError, ValueError, TypeError):
            pass
        raise Forbidden("Segment programme evidence unavailable", code="content_restricted")
