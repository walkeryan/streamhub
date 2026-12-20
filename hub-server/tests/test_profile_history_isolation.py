from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

from app.services.continue_watching import Entry
from app.services.home import HomeService


async def test_continue_watching_never_imports_shared_source_history() -> None:
    own = {"id": "lib:s:own"}
    saved = {"lib:s:own": SimpleNamespace(ref_id="lib:s:own")}
    watching = SimpleNamespace(entries=AsyncMock(return_value=[Entry("lib:s:own")]))
    catalog = SimpleNamespace(tiles_for_ids=AsyncMock(return_value=[own]))
    sources = Mock()
    service = HomeService(catalog, Mock(), Mock(), Mock(), sources, Mock(), Mock(), watching=watching)
    ctx = SimpleNamespace(sources={"s": SimpleNamespace(enabled=True, type="plex")}, progress=saved)
    assert await service.continue_watching("profile-b", ctx) == [own]
    # Built from the profile's own saved positions, and from nothing a source says was watched.
    assert watching.entries.await_args.args[0] is saved
    catalog.tiles_for_ids.assert_awaited_once_with(["lib:s:own"], ctx)
    sources.provider.assert_not_called()
