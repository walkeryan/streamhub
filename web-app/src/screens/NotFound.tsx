import { Button, Empty } from '../components/ui'
import { FocusGroup } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'

/** An address the app has no screen for (an old bookmark, a mistyped link): said plainly, with the way home. */
export function NotFound() {
  const go = useGo()
  useRestoreFocus(true, 'notfound:home')
  return (
    <div className="page-pad" data-testid="not-found">
      <Empty icon="search" title="Page not found" hint="There is nothing at this address. It may be an old link, or a page that has moved.">
        <FocusGroup className="ds-empty-actions">
          <Button focusKey="notfound:home" primary icon="home" onEnter={() => go('/')}>Go home</Button>
          <Button focusKey="notfound:search" icon="search" onEnter={() => go('/search')}>Search</Button>
        </FocusGroup>
      </Empty>
    </div>
  )
}
