import { useEffect, useImperativeHandle, useRef, useState, type Ref } from 'react'
import { FocusGroup, Focusable, type FocusableHandle } from '../nav/Focusable'
import { Popover } from '../components/ChipMenu'
import { Button, Modal } from '../components/ui'
import { usePhone } from '../lib/layout'
import { doesFocusableExist, getCurrentFocusKey, setFocus } from '../nav/spatial'
import { GlassIconButton, type GlassSize } from './GlassIconButton'
import { Icon, type IconName } from './icons'

export interface OverflowItem {
  key: string; icon: IconName; label: string; onEnter: () => void
  testId?: string; pressed?: boolean; disabled?: boolean
  /** Items are grouped in the order given; a rule separates one group from the next. */
  group?: number
  /** Toggles in place (Favorite): the menu stays open and then names what it has become. */
  keepOpen?: boolean
  /** Filled glyph while pressed (the heart). */
  fillWhenPressed?: boolean
  /** Removes or deletes: drawn in the danger colour. Keep these in a last group of their own. */
  danger?: boolean
}

/** For an owner that opens the menu another way than its button (a card: holding OK, the Menu key). */
export interface OverflowMenuHandle { open: () => void }

/**
 * The ⋯ button and the seldom-used actions behind it. A short list under the button on a TV or a desktop
 * (drawn over the page, placed from the button, Back closes it and puts focus back on the button); a sheet
 * from the bottom edge, with Close, on a phone. Focus keys: the button is `focusKey`, the list
 * `${menuKey}`, each item `${menuKey}:${item.key}`. Renders nothing when there are no items.
 *
 * `layout="fan"` (a card's actions): the same items as round icon buttons in a row that runs out from
 * the button, each named by its tooltip. A phone keeps the sheet, where a finger has words to press.
 * `pointerOnly`: the button is no stop for the arrows; its owner opens the menu through `controls`.
 */
export function OverflowMenu({ focusKey, menuKey, items, title, label = 'More actions', tip = 'More', icon = 'dots', status, testId, menuTestId, size, onOpenChange, controls, layout = 'list', pointerOnly }: {
  focusKey: string; menuKey: string; items: OverflowItem[]
  /** The sheet's heading on a phone (usually the title's name). */
  title: string
  label?: string; tip?: string | false; icon?: IconName; status?: 'active' | 'pending' | 'busy' | 'error'; testId?: string; menuTestId?: string; size?: GlassSize; onOpenChange?: (open: boolean) => void
  controls?: Ref<OverflowMenuHandle>
  layout?: 'list' | 'fan'; pointerOnly?: boolean
}) {
  const phone = usePhone()
  const [open, setOpen] = useState(false)
  const button = useRef<FocusableHandle>(null)
  const changeOpen = (next: boolean) => { setOpen(next); onOpenChange?.(next) }
  useImperativeHandle(controls, () => ({ open: () => changeOpen(true) }))
  const first = items.length ? `${menuKey}:${(items.find(item => !item.disabled) ?? items[0]!).key}` : ''
  // The items can change under an open menu (a card's load, then name what they are): focus stays inside it.
  const keys = items.map(item => item.key).join('|')
  useEffect(() => {
    if (open && first && !doesFocusableExist(getCurrentFocusKey())) void setFocus(first)
  }, [open, keys, first])
  if (!items.length) return null
  const run = (item: OverflowItem) => {
    if (item.keepOpen) return item.onEnter()
    changeOpen(false)
    item.onEnter()
  }
  const fan = layout === 'fan' && !phone
  const list = fan ? (
    <FocusGroup focusKey={menuKey} boundary className="ds-fan-list" role="toolbar" label={label} data-testid={menuTestId}>
      {items.map(item => <GlassIconButton key={item.key} focusKey={`${menuKey}:${item.key}`} icon={item.icon} label={item.label} size="sm" scroll={false}
        pressed={item.pressed} fillWhenPressed={item.fillWhenPressed} disabled={item.disabled} testId={item.testId}
        className={item.danger ? 'ds-fan-danger' : undefined} onEnter={() => run(item)} />)}
    </FocusGroup>
  ) : (
    <FocusGroup focusKey={menuKey} boundary className="ds-menu-list" role="menu" label={label} data-testid={menuTestId}>
      {items.map((item, i) => <span key={item.key} style={{ display: 'contents' }}>
        {i > 0 && (item.group ?? 0) !== (items[i - 1]!.group ?? 0) && <hr className="ds-menu-sep" />}
        <Focusable focusKey={`${menuKey}:${item.key}`} className="ds-menu-item" data={{ danger: item.danger || undefined }} role="menuitem" label={item.label} aria-pressed={item.pressed} disabled={item.disabled}
          data-testid={item.testId} onEnter={() => run(item)}>
          <Icon name={item.icon} filled={item.fillWhenPressed && item.pressed ? true : undefined} /><span>{item.label}</span>
        </Focusable>
      </span>)}
      {phone && <Button focusKey={`${menuKey}:close`} ghost onEnter={() => changeOpen(false)}>Close</Button>}
    </FocusGroup>
  )
  return <>
    <GlassIconButton focusKey={focusKey} icon={icon} status={status} label={label} tip={tip} size={size} buttonRef={button} expanded={open} popup={phone ? 'dialog' : 'menu'}
      onEnter={() => changeOpen(true)} testId={testId} pointerOnly={pointerOnly} />
    {phone ? <Modal open={open} onClose={() => changeOpen(false)} title={title} firstFocusKey={first} variant="sheet">{list}</Modal>
      : open && <Popover anchor={button} firstFocusKey={first} onClose={() => changeOpen(false)} side={fan ? 'right' : 'below'} className={fan ? 'ds-fan' : 'ds-menu'}>{list}</Popover>}
  </>
}
