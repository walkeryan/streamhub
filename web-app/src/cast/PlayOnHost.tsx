import { useEffect } from 'react'
import { usePlayAction } from '../components/playAction'
import { inTvShell } from '../shell'
import { useSession } from '../store/session'
import { PlayOnSheet } from './PlayOnSheet'
import { RemoteControls } from './RemoteControls'
import { WebReceiver } from './WebReceiver'
import { registerTilePlay } from './usePlayOn'

/**
 * Play on…, mounted once beside the player: the sheet a long press opens, the remote bar for the
 * device chosen, and this browser's own receiver. Inside the Android TV app none of it: the TV receives
 * through its native player (cast/ReceiverPanel) and never sends playback elsewhere.
 */
export function PlayOnHost() {
  const profile = useSession((s) => s.profile?.id)
  const play = usePlayAction()
  useEffect(() => { registerTilePlay((tile) => void play(tile)); return () => registerTilePlay(null) })
  if (!profile || inTvShell()) return null
  return <>
    <PlayOnSheet />
    <RemoteControls />
    <WebReceiver key={profile} />
  </>
}
