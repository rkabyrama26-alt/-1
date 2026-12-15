export type StreamFormat = 'hls' | 'dash' | 'mpegts' | 'flv' | 'native';

export interface ChannelLike {
  stream_id?: string | number;
  name?: string;
  stream_icon?: string;
  category_id?: string | number;
  direct_source?: string;
  stream_url?: string;
  url?: string;
  container_extension?: string;
}

export interface XtreamConfig {
  host: string;
  username: string;
  password: string;
}

export class TempMemoryCache<T> {
  private readonly store = new Map<string, { value: T; expiresAt: number }>();
  private readonly maxEntries: number;
  private readonly defaultTtlMs: number;

  constructor(maxEntries = 200, defaultTtlMs = 300000) {
    this.maxEntries = maxEntries;
    this.defaultTtlMs = defaultTtlMs;
  }

  get(key: string, now = Date.now()): T | undefined {
    const entry = this.store.get(key);
    if (!entry) return undefined;
    if (entry.expiresAt <= now) {
      this.store.delete(key);
      return undefined;
    }
    // Refresh LRU order
    this.store.delete(key);
    this.store.set(key, entry);
    return entry.value;
  }

  take(key: string, now = Date.now()): T | undefined {
    const val = this.get(key, now);
    if (val !== undefined) {
      this.store.delete(key);
    }
    return val;
  }

  set(key: string, value: T, ttlMs = this.defaultTtlMs, now = Date.now()): void {
    if (this.store.has(key)) {
      this.store.delete(key);
    } else if (this.store.size >= this.maxEntries) {
      const oldestKey = this.store.keys().next().value;
      if (oldestKey !== undefined) {
        this.store.delete(oldestKey);
      }
    }
    this.store.set(key, { value, expiresAt: now + ttlMs });
  }

  has(key: string, now = Date.now()): boolean {
    return this.get(key, now) !== undefined;
  }

  clear(): void {
    this.store.clear();
  }

  get size(): number {
    return this.store.size;
  }
}

export function detectStreamFormatFromUrl(rawUrl: string): StreamFormat | 'unknown' {
  if (!rawUrl || typeof rawUrl !== 'string') return 'unknown';
  const url = rawUrl.trim();
  const cleanUrl = url.split('#')[0];
  const [pathPart, queryPart = ''] = cleanUrl.split('?');
  const lowerPath = pathPart.toLowerCase();
  const lowerQuery = queryPart.toLowerCase();
  const lowerFull = cleanUrl.toLowerCase();

  if (
    /\.m3u8?$/.test(lowerPath) ||
    /(?:^|[&?])(?:format|type|output|ext)=m3u8?(?:&|$)/.test('?' + lowerQuery) ||
    /\/hls\//.test(lowerPath) ||
    /\.m3u8(?:[/?&]|$)/.test(lowerFull)
  ) {
    return 'hls';
  }

  if (
    /\.mpd$/.test(lowerPath) ||
    /(?:^|[&?])(?:format|type|output|ext)=(?:mpd|dash)(?:&|$)/.test('?' + lowerQuery) ||
    /\/dash\//.test(lowerPath) ||
    /\.mpd(?:[/?&]|$)/.test(lowerFull)
  ) {
    return 'dash';
  }

  if (
    /\.(?:ts|m2ts|mts)$/.test(lowerPath) ||
    /(?:^|[&?])(?:format|type|output|ext)=(?:ts|mpegts)(?:&|$)/.test('?' + lowerQuery)
  ) {
    return 'mpegts';
  }

  if (
    /\.flv$/.test(lowerPath) ||
    /(?:^|[&?])(?:format|type|output|ext)=flv(?:&|$)/.test('?' + lowerQuery)
  ) {
    return 'flv';
  }

  if (
    /\.(?:mp4|m4v|mov|mkv|webm|ogv|ogg|mp3|aac|m4a|wav|opus|3gp)$/.test(lowerPath) ||
    /(?:^|[&?])(?:format|type|output|ext)=(?:mp4|mkv|webm|mp3|aac)(?:&|$)/.test('?' + lowerQuery)
  ) {
    return 'native';
  }

  return 'unknown';
}

export function detectStreamFormatFromHeadersAndBytes(
  contentType: string | null | undefined,
  firstBytes?: Uint8Array | null
): StreamFormat | 'unknown' {
  const ct = (contentType || '').toLowerCase();
  if (ct.includes('mpegurl') || ct.includes('x-mpegurl') || ct.includes('vnd.apple.mpegurl')) {
    return 'hls';
  }
  if (ct.includes('dash+xml')) {
    return 'dash';
  }
  if (ct.includes('mp2t') || ct.includes('video/mpeg')) {
    return 'mpegts';
  }
  if (ct.includes('x-flv') || ct.includes('video/flv')) {
    return 'flv';
  }
  if (
    ct.includes('video/mp4') ||
    ct.includes('video/webm') ||
    ct.includes('video/x-matroska') ||
    ct.includes('video/quicktime') ||
    ct.includes('audio/')
  ) {
    return 'native';
  }

  if (firstBytes && firstBytes.length > 0) {
    const headAscii = Array.from(firstBytes.slice(0, 64))
      .map((b) => (b >= 32 && b < 127 ? String.fromCharCode(b) : ' '))
      .join('');
    if (headAscii.includes('#EXTM3U')) return 'hls';
    if (headAscii.includes('<MPD')) return 'dash';
    if (firstBytes[0] === 0x46 && firstBytes[1] === 0x4c && firstBytes[2] === 0x56) return 'flv';
    if (firstBytes[0] === 0x47 && (firstBytes.length < 189 || firstBytes[188] === 0x47)) {
      return 'mpegts';
    }
    if (headAscii.includes('ftyp') || (firstBytes[0] === 0x1a && firstBytes[1] === 0x45 && firstBytes[2] === 0xdf && firstBytes[3] === 0xa3)) {
      return 'native';
    }
  }

  return 'unknown';
}

export function resolveChannelUrl(ch: ChannelLike, config: XtreamConfig): string {
  const direct = (ch.direct_source || ch.stream_url || ch.url || '').trim();
  if (direct) return direct;
  const ext = (ch.container_extension || 'm3u8').replace(/^\./, '').trim() || 'm3u8';
  return `${config.host}/live/${encodeURIComponent(config.username)}/${encodeURIComponent(config.password)}/${ch.stream_id}.${ext}`;
}

export function buildZeroRetryHlsConfig(live: boolean, isWeak: boolean) {
  return {
    enableWorker: true,
    enableSoftwareAES: true,
    lowLatencyMode: live,
    liveSyncDurationCount: live ? (isWeak ? 1.5 : 2) : 0,
    liveMaxLatencyDurationCount: live ? (isWeak ? 3 : 4) : 0,
    liveDurationInfinity: live,
    liveBackBufferLength: live ? (isWeak ? 2 : 6) : 0,

    maxBufferLength: live ? (isWeak ? 8 : 14) : (isWeak ? 12 : 30),
    maxMaxBufferLength: live ? (isWeak ? 12 : 24) : (isWeak ? 18 : 60),
    maxBufferSize: isWeak ? 12 * 1024 * 1024 : 28 * 1024 * 1024,
    backBufferLength: live ? (isWeak ? 3 : 8) : (isWeak ? 5 : 15),
    maxBufferHole: 0.2,

    manifestLoadingMaxRetry: 0,
    manifestLoadingRetryDelay: 0,
    levelLoadingMaxRetry: 0,
    levelLoadingRetryDelay: 0,
    fragLoadingMaxRetry: 0,
    fragLoadingRetryDelay: 0,
    keyLoadingMaxRetry: 0,
    keyLoadingRetryDelay: 0,
    nudgeMaxRetry: 0,

    manifestLoadingTimeOut: 3500,
    levelLoadingTimeOut: 3500,
    fragLoadingTimeOut: 6000,

    startLevel: isWeak ? 0 : -1,
    capLevelToPlayerSize: true,
    capLevelOnFPSDrop: true,
    abrEwmaDefaultEstimate: isWeak ? 600000 : 1800000,
    abrEwmaFastLive: 2.0,
    abrEwmaSlowLive: 5.0,
    abrBandWidthFactor: isWeak ? 0.75 : 0.9,
    abrBandWidthUpFactor: isWeak ? 0.6 : 0.9,
    abrMaxWithRealBitrate: true,

    testBandwidth: false,
    progressive: true,
    startFragPrefetch: true,
    autoStartLoad: true
  };
}

export function buildZeroRetryMpegtsConfig(live: boolean, isWeak: boolean) {
  return {
    enableWorker: true,
    enableStashBuffer: false,
    stashInitialSize: isWeak ? 32 : 96,
    liveBufferLatencyChasing: live,
    liveBufferLatencyMaxLatency: live ? (isWeak ? 2.5 : 3.5) : 8,
    liveBufferLatencyMinRemain: live ? 0.8 : 2,
    autoCleanupSourceBuffer: true,
    autoCleanupMaxBackwardDuration: live ? (isWeak ? 4 : 10) : 20,
    autoCleanupMinBackwardDuration: live ? (isWeak ? 2 : 5) : 10,
    lazyLoad: false,
    lazyLoadMaxDuration: 30,
    lazyLoadRecoverDuration: 4,
    fixAudioTimestampGap: true,
    accurateSeek: false
  };
}

export interface NativeRectInput {
  left: number;
  top: number;
  width: number;
  height: number;
}

export interface NativeOverlayBounds {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface AndroidPlayerBridge {
  playInline?: (
    url: string,
    title: string,
    isLive: boolean,
    x: number,
    y: number,
    width: number,
    height: number
  ) => void;
  updateInlineBounds?: (x: number, y: number, width: number, height: number) => void;
  stopInline?: () => void;
  openPlayer?: (url: string, title: string, isLive: boolean) => void;
  prewarm?: (url: string) => void;
  setMuted?: (muted: boolean) => void;
  setVolume?: (volume: number) => void;
  pauseInline?: () => void;
  resumeInline?: () => void;
  toggleStretch?: (stretched: boolean) => void;
  getQualities?: () => string;
  setQuality?: (index: number) => void;
}

export function decodeStreamUrl(rawUrl: string): string {
  if (!rawUrl || typeof rawUrl !== 'string') return '';
  let finalUrl = rawUrl;
  const idx = rawUrl.indexOf('id=');
  if (idx !== -1) {
    try {
      let encodedPart = rawUrl.slice(idx + 3).split('&')[0];
      if (encodedPart && encodedPart.includes('%')) {
        try { encodedPart = decodeURIComponent(encodedPart); } catch { /* ignore */ }
      }
      if (encodedPart) {
        const atobFn = typeof globalThis.atob === 'function'
          ? globalThis.atob
          : (str: string) => Buffer.from(str, 'base64').toString('binary');
        finalUrl = atobFn(atobFn(encodedPart));
      }
    } catch {
      finalUrl = rawUrl;
    }
  }
  return finalUrl.trim();
}

export function computeNativeOverlayBounds(
  rect: NativeRectInput,
  devicePixelRatio = 1
): NativeOverlayBounds {
  const dpr = Number.isFinite(devicePixelRatio) && devicePixelRatio > 0 ? devicePixelRatio : 1;
  return {
    x: Math.max(0, Math.round((rect.left || 0) * dpr)),
    y: Math.max(0, Math.round((rect.top || 0) * dpr)),
    width: Math.max(1, Math.round((rect.width || 0) * dpr)),
    height: Math.max(1, Math.round((rect.height || 0) * dpr)),
  };
}

export function shouldMuteAutoplay(
  bridge: AndroidPlayerBridge | undefined | null,
  requestedMuted: boolean
): boolean {
  if (bridge && typeof bridge.playInline === 'function') {
    return false;
  }
  return !!requestedMuted;
}

export function buildAndroidVideoIntent(rawUrl: string, title?: string): string {
  const finalUrl = decodeStreamUrl(rawUrl);
  const streamTitle = typeof title === 'string' && title.trim() ? title.trim() : 'نجم الشاشات';
  const match = /^([a-z][a-z0-9+.-]*):\/\/(.*)$/i.exec(finalUrl);
  if (match) {
    const scheme = match[1].toLowerCase();
    const rest = match[2];
    return (
      `intent://${rest}#Intent;` +
      `scheme=${scheme};` +
      'action=android.intent.action.VIEW;' +
      'type=video/*;' +
      `S.title=${encodeURIComponent(streamTitle)};` +
      'end'
    );
  }
  return (
    `intent:${finalUrl}#Intent;` +
    'action=android.intent.action.VIEW;' +
    'type=video/*;' +
    `S.title=${encodeURIComponent(streamTitle)};` +
    'end'
  );
}

const ALLOWED_STREAM_SCHEMES = new Set(['http:', 'https:', 'rtsp:', 'rtmp:', 'udp:', 'rtp:']);

export function isAllowedStreamUrl(rawUrl: string): boolean {
  if (!rawUrl || typeof rawUrl !== 'string') return false;
  const trimmed = rawUrl.trim();
  if (!trimmed || trimmed.length > 4096) return false;
  try {
    const parsed = new URL(trimmed);
    return ALLOWED_STREAM_SCHEMES.has(parsed.protocol.toLowerCase());
  } catch {
    return false;
  }
}

export type NativeRecoveryAction =
  | 'behind_live_window'
  | 'fallback_hls'
  | 'reconnect'
  | 'fatal';

export function classifyNativePlaybackError(params: {
  errorKind: 'behind_live_window' | 'parsing' | 'network' | 'bad_http' | 'other';
  httpStatus?: number;
  currentFormat: StreamFormat | 'unknown';
  triedHlsFallback: boolean;
  reconnectAttempt: number;
  maxReconnects?: number;
}): NativeRecoveryAction {
  const maxReconnects = params.maxReconnects ?? 3;
  if (params.errorKind === 'behind_live_window') {
    return 'behind_live_window';
  }
  if (
    params.errorKind === 'bad_http' &&
    (params.httpStatus === 401 ||
      params.httpStatus === 403 ||
      params.httpStatus === 404 ||
      params.httpStatus === 410)
  ) {
    return 'fatal';
  }
  if (
    params.errorKind === 'parsing' &&
    !params.triedHlsFallback &&
    params.currentFormat !== 'hls'
  ) {
    return 'fallback_hls';
  }
  if (
    (params.errorKind === 'network' || params.errorKind === 'bad_http') &&
    params.reconnectAttempt < maxReconnects
  ) {
    return 'reconnect';
  }
  return 'fatal';
}

export function computeReconnectDelayMs(attemptIndex: number): number {
  const idx = Math.max(0, Math.floor(attemptIndex));
  if (idx === 0) return 700;
  if (idx === 1) return 1400;
  return 2600;
}

export function dispatchAndroidPlayer(
  bridge: AndroidPlayerBridge | undefined | null,
  rawUrl: string,
  title: string,
  isLive: boolean
): { mode: 'native-android' | 'intent-fallback' | 'rejected'; url: string; intentUrl?: string } {
  const url = decodeStreamUrl(rawUrl);
  if (!isAllowedStreamUrl(url)) {
    return { mode: 'rejected', url: '' };
  }
  if (bridge && typeof bridge.openPlayer === 'function') {
    bridge.openPlayer(url, title || 'نجم الشاشات', isLive);
    return { mode: 'native-android', url };
  }
  return { mode: 'intent-fallback', url, intentUrl: buildAndroidVideoIntent(url, title) };
}

