/* The parts of Google's Cast sender library (cast_sender.js, loaded from gstatic) that cast/chromecast.ts uses. */

export interface ChromeMediaInfo {
  streamType?: string; metadata?: unknown; duration?: number; customData?: unknown
  hlsSegmentFormat?: string; hlsVideoSegmentFormat?: string
}
export interface ChromeMetadata { title?: string; subtitle?: string; images?: unknown[] }
export interface ChromeLoadRequest { autoplay?: boolean; currentTime?: number }
/** chrome.cast.media.Media: the device's playback, for why it ended. */
export interface ChromeMedia { idleReason: string | null; playerState: string }

export interface CastSession {
  getCastDevice(): { friendlyName: string }
  loadMedia(request: ChromeLoadRequest): Promise<string | undefined>
  getMediaSession(): ChromeMedia | null
}
export interface CastContext {
  setOptions(options: { receiverApplicationId: string; autoJoinPolicy: string }): void
  getCastState(): string
  getCurrentSession(): CastSession | null
  requestSession(): Promise<string | undefined>
  endCurrentSession(stopCasting: boolean): void
  addEventListener(type: string, handler: () => void): void
}
export interface RemotePlayer {
  isConnected: boolean; isMediaLoaded: boolean; isPaused: boolean; playerState: string | null
  currentTime: number; duration: number; mediaInfo: ChromeMediaInfo | null
}
export interface RemotePlayerController {
  playOrPause(): void; stop(): void; seek(): void
  addEventListener(type: string, handler: () => void): void
}

export interface CastSdkWindow {
  __onGCastApiAvailable?: (available: boolean) => void
  cast?: {
    framework?: {
      CastContext: { getInstance(): CastContext }
      RemotePlayer: new () => RemotePlayer
      RemotePlayerController: new (player: RemotePlayer) => RemotePlayerController
      CastContextEventType: { CAST_STATE_CHANGED: string; SESSION_STATE_CHANGED: string }
      RemotePlayerEventType: { ANY_CHANGE: string }
      CastState: { NO_DEVICES_AVAILABLE: string; NOT_CONNECTED: string; CONNECTING: string; CONNECTED: string }
    }
  }
  chrome?: {
    cast?: {
      AutoJoinPolicy: { ORIGIN_SCOPED: string }
      Image: new (url: string) => unknown
      media: {
        DEFAULT_MEDIA_RECEIVER_APP_ID: string
        StreamType: { BUFFERED: string; LIVE: string }
        MediaInfo: new (contentId: string, contentType: string) => ChromeMediaInfo
        GenericMediaMetadata: new () => ChromeMetadata
        LoadRequest: new (info: ChromeMediaInfo) => ChromeLoadRequest
      }
    }
  }
}
