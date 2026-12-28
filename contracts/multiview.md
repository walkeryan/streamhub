# Atomic multiview admission

`POST /api/v1/playback/multiview` accepts `panes` (exactly two existing
PlaybackRequest objects) and `recovery_generation` from the deliberate-play
`/playback/generation` request. It returns `lease_id`, `expires_in_seconds: 60`,
and two complete PlaybackDescriptors. Clients must obtain this response before
starting either pane. Legacy sequential `multiview`/`companion_id` resolve requests
are rejected with `multiview_atomic_required`.

Admission supports two distinct new live codec-copy HLS producers only. Direct,
external-app, transcoded, archive, and DVR playback are unsupported. Both provider
capacities must be known. Capacity one on a shared source rejects the whole pair
without starting either stream. An already-active requested producer must be
stopped before reserving a pair; the requesting device's own ordinary live streams
(the channel it was watching when it asked for a second, and one it zapped away
from that has not been cleared yet) are stopped by admission itself, as a feed
switch's `replaces` is. A stream another device or viewer, a recording, a room or
the buffer uses is not, and the pair is rejected with `source_busy`. Sessions of
the source that nobody polls any more (a requested channel's among them) give way
before the pair is rejected, but only when that admits the pair: a pair that is
rejected with `multiview_capacity` has stopped nobody else's session. No capacity
values are changed by admission.

The shared lock counts HLS producers, HTTP proxy requests (including playlists),
shared-live upstreams, and pending pair reservations. Multiple ordinary viewers
of one HLS/shared-live producer count once. Pair producers are exclusive to their
lease; other sessions cannot join them. Independent direct/external application
sessions are inherently unobservable and are not covered by this budget.

Signed pane grants bind profile, login session, recovery generation (through the
server lease), source, channel policy, selected audio variant/consent, and preferred
languages. Every pane request revalidates session, source, policy, audio, capacity,
and lease. Changing audio preferences requires new admission. PIN/policy/session
revocation invalidates the grants through existing authorization checks.

Valid stream requests renew the pair's 60-second inactivity lease. Unused/expired
leases are stopped by the periodic reaper (up to 10 seconds after expiry); an
expired grant cannot renew itself. Explicit cleanup is
`POST /api/v1/playback/multiview/release {"lease_id":"..."}` using the same profile
and session. Release is idempotent and stops both producers. Authorization failure, a capacity
refusal, or Stop all streams releases both, and the server logs the reason. A pane
whose source does not open (the server asks a source that answers 5xx at start
again a few times first) or whose producer dies answers 502 and keeps its place:
the other pane plays on, and the failed pane's next request starts it again.
Failed process termination retains the occupied slots.

A pane's playlist lists the last 30 seconds (15 segments) rather than an ordinary
live playlist's 12, and its address stays good while the lease is renewed: a pane
that failed prepares the same address again; it never resolves alone.

Local buffer recording is not offered for a pair. Ordinary playback and its existing
DVR authorization remain separate. Production capacity remains unchanged; capacity
two is covered only by synthetic tests, not a production playback acceptance test.

## Pairs that are not two live channels

The TV's split screen also shows a channel beside a film or an episode, or two
titles. Those are not admitted here: each pane is an ordinary
`POST /playback/resolve`, counted and limited like any other play (at most one
of them holds a provider connection for a live channel). This endpoint stays
for two live channels only and still answers `multiview_live_only` otherwise.
