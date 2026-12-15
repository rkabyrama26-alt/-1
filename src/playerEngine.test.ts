import test from 'node:test';
import assert from 'node:assert/strict';
import {
  TempMemoryCache,
  detectStreamFormatFromUrl,
  detectStreamFormatFromHeadersAndBytes,
  resolveChannelUrl,
  buildZeroRetryHlsConfig,
  buildZeroRetryMpegtsConfig,
  decodeStreamUrl,
  computeNativeOverlayBounds,
  dispatchAndroidPlayer,
  shouldMuteAutoplay,
  buildAndroidVideoIntent,
  isAllowedStreamUrl,
  classifyNativePlaybackError,
  computeReconnectDelayMs
} from './playerEngine';

test('detectStreamFormatFromUrl handles all major video/audio/live formats', () => {
  assert.equal(detectStreamFormatFromUrl('http://305bo.xgek.codes/live/u/p/123.m3u8'), 'hls');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/stream/playlist.m3u8?token=abc'), 'hls');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/play?format=m3u8&id=1'), 'hls');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/hls/channel1'), 'hls');

  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/live/stream.mpd?auth=123'), 'dash');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/dash/manifest'), 'dash');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/play?type=dash'), 'dash');

  assert.equal(detectStreamFormatFromUrl('http://305bo.xgek.codes/live/u/p/123.ts'), 'mpegts');
  assert.equal(detectStreamFormatFromUrl('http://305bo.xgek.codes/play?output=ts'), 'mpegts');
  assert.equal(detectStreamFormatFromUrl('http://305bo.xgek.codes/live/u/p/123.flv'), 'flv');

  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/video.mp4'), 'native');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/movie.mkv?k=1'), 'native');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/clip.webm'), 'native');
  assert.equal(detectStreamFormatFromUrl('https://cdn.example.com/radio.aac'), 'native');

  assert.equal(detectStreamFormatFromUrl('http://305bo.xgek.codes/live/u/p/12345'), 'unknown');
});

test('detectStreamFormatFromHeadersAndBytes sniffs content-type and magic bytes accurately', () => {
  assert.equal(detectStreamFormatFromHeadersAndBytes('application/vnd.apple.mpegurl'), 'hls');
  assert.equal(detectStreamFormatFromHeadersAndBytes('application/dash+xml'), 'dash');
  assert.equal(detectStreamFormatFromHeadersAndBytes('video/mp2t'), 'mpegts');
  assert.equal(detectStreamFormatFromHeadersAndBytes('video/x-flv'), 'flv');
  assert.equal(detectStreamFormatFromHeadersAndBytes('video/mp4'), 'native');

  const hlsBytes = new TextEncoder().encode('#EXTM3U\n#EXT-X-VERSION:3');
  assert.equal(detectStreamFormatFromHeadersAndBytes('application/octet-stream', hlsBytes), 'hls');

  const dashBytes = new TextEncoder().encode('<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011">');
  assert.equal(detectStreamFormatFromHeadersAndBytes('', dashBytes), 'dash');

  const tsBytes = new Uint8Array(200);
  tsBytes[0] = 0x47;
  tsBytes[188] = 0x47;
  assert.equal(detectStreamFormatFromHeadersAndBytes('application/octet-stream', tsBytes), 'mpegts');

  const flvBytes = new Uint8Array([0x46, 0x4c, 0x56, 0x01]);
  assert.equal(detectStreamFormatFromHeadersAndBytes('', flvBytes), 'flv');
});

test('resolveChannelUrl supports direct_source, stream_url, container_extension, and default m3u8', () => {
  const cfg = { host: 'http://305bo.xgek.codes', username: 'u1', password: 'p1' };
  assert.equal(
    resolveChannelUrl({ stream_id: 42, direct_source: 'http://alt.tv/ch.ts' }, cfg),
    'http://alt.tv/ch.ts'
  );
  assert.equal(
    resolveChannelUrl({ stream_id: 42, stream_url: 'https://alt.tv/live.mpd' }, cfg),
    'https://alt.tv/live.mpd'
  );
  assert.equal(
    resolveChannelUrl({ stream_id: 42, container_extension: 'ts' }, cfg),
    'http://305bo.xgek.codes/live/u1/p1/42.ts'
  );
  assert.equal(
    resolveChannelUrl({ stream_id: 42 }, cfg),
    'http://305bo.xgek.codes/live/u1/p1/42.m3u8'
  );
});

test('buildZeroRetryHlsConfig and buildZeroRetryMpegtsConfig enforce 0 retries and fast low-latency buffers', () => {
  const hlsLive = buildZeroRetryHlsConfig(true, false);
  assert.equal(hlsLive.manifestLoadingMaxRetry, 0);
  assert.equal(hlsLive.levelLoadingMaxRetry, 0);
  assert.equal(hlsLive.fragLoadingMaxRetry, 0);
  assert.equal(hlsLive.keyLoadingMaxRetry, 0);
  assert.equal(hlsLive.nudgeMaxRetry, 0);
  assert.equal(hlsLive.lowLatencyMode, true);
  assert.equal(hlsLive.startFragPrefetch, true);
  assert.equal(hlsLive.testBandwidth, false);

  const mpegtsLive = buildZeroRetryMpegtsConfig(true, false);
  assert.equal(mpegtsLive.enableStashBuffer, false);
  assert.equal(mpegtsLive.lazyLoad, false);
  assert.equal(mpegtsLive.liveBufferLatencyChasing, true);
});

test('TempMemoryCache enforces TTL expiration, LRU eviction, and one-shot take()', () => {
  const cache = new TempMemoryCache<string>(2, 1000);
  cache.set('a', '1', 1000, 100);
  cache.set('b', '2', 1000, 100);
  assert.equal(cache.get('a', 200), '1'); // 'a' becomes MRU, 'b' is LRU
  cache.set('c', '3', 1000, 250); // evicts 'b'
  assert.equal(cache.get('b', 300), undefined);
  assert.equal(cache.get('a', 300), '1');
  assert.equal(cache.take('c', 300), '3');
  assert.equal(cache.get('c', 300), undefined);
  assert.equal(cache.get('a', 2000), undefined); // expired
});

test('decodeStreamUrl decodes double-base64 id parameters and preserves plain URLs', () => {
  const raw = 'https://cdn.example.com/live/101.m3u8';
  const doubleEncoded = Buffer.from(Buffer.from(raw).toString('base64')).toString('base64');
  assert.equal(decodeStreamUrl(`https://proxy.example.com/go?id=${doubleEncoded}`), raw);
  assert.equal(decodeStreamUrl(`  ${raw}  `), raw);
});

test('computeNativeOverlayBounds scales WebView CSS coordinates to physical Android pixels', () => {
  const bounds = computeNativeOverlayBounds({ left: 10, top: 20.4, width: 360.2, height: 202.5 }, 2.75);
  assert.deepEqual(bounds, { x: 28, y: 56, width: 991, height: 557 });
});

test('dispatchAndroidPlayer routes to native Android bridge when present and intent-fallback otherwise', () => {
  const calls: Array<{ url: string; title: string; isLive: boolean }> = [];
  const bridge = {
    openPlayer: (url: string, title: string, isLive: boolean) => {
      calls.push({ url, title, isLive });
    }
  };
  const res1 = dispatchAndroidPlayer(bridge, 'http://tv.test/1.ts', 'بي إن سبورت', true);
  assert.equal(res1.mode, 'native-android');
  assert.deepEqual(calls, [{ url: 'http://tv.test/1.ts', title: 'بي إن سبورت', isLive: true }]);

  const res2 = dispatchAndroidPlayer(undefined, 'http://tv.test/1.ts', 'Channel', true);
  assert.equal(res2.mode, 'intent-fallback');
  assert.equal(res2.url, 'http://tv.test/1.ts');
  assert.ok(res2.intentUrl && !res2.intentUrl.includes('com.xpola.player'));
});

test('shouldMuteAutoplay unmutes native Android ExoPlayer and preserves browser mute', () => {
  assert.equal(shouldMuteAutoplay({ playInline: () => {} }, true), false);
  assert.equal(shouldMuteAutoplay(undefined, true), true);
  assert.equal(shouldMuteAutoplay(undefined, false), false);
});

test('buildAndroidVideoIntent creates system-wide video/* intent without hardcoded package lock', () => {
  const intent = buildAndroidVideoIntent('http://tv.test/live.m3u8', 'بي إن سبورت');
  assert.ok(intent.startsWith('intent://tv.test/live.m3u8#Intent;'));
  assert.ok(intent.includes('scheme=http;'));
  assert.ok(intent.includes('action=android.intent.action.VIEW;'));
  assert.ok(intent.includes('type=video/*;'));
  assert.ok(!intent.includes('package=com.xpola.player'));
});

test('isAllowedStreamUrl validates safe streaming protocols and blocks dangerous schemes', () => {
  assert.equal(isAllowedStreamUrl('http://305bo.xgek.codes/live/u/p/123.ts'), true);
  assert.equal(isAllowedStreamUrl('https://cdn.example.com/live/stream.m3u8'), true);
  assert.equal(isAllowedStreamUrl('https://cdn.example.com/live/stream.mpd'), true);
  assert.equal(isAllowedStreamUrl('rtsp://cam.example.com/live'), true);
  assert.equal(isAllowedStreamUrl('rtmp://live.example.com/app/stream'), true);

  assert.equal(isAllowedStreamUrl('javascript:alert(1)'), false);
  assert.equal(isAllowedStreamUrl('file:///etc/passwd'), false);
  assert.equal(isAllowedStreamUrl('content://media/external/video/1'), false);
  assert.equal(isAllowedStreamUrl(''), false);

  const rejected = dispatchAndroidPlayer(undefined, 'javascript:alert(1)', 'Bad', true);
  assert.equal(rejected.mode, 'rejected');
});

test('classifyNativePlaybackError and computeReconnectDelayMs implement smart recovery', () => {
  assert.equal(
    classifyNativePlaybackError({
      errorKind: 'behind_live_window',
      currentFormat: 'hls',
      triedHlsFallback: false,
      reconnectAttempt: 0
    }),
    'behind_live_window'
  );
  assert.equal(
    classifyNativePlaybackError({
      errorKind: 'parsing',
      currentFormat: 'mpegts',
      triedHlsFallback: false,
      reconnectAttempt: 0
    }),
    'fallback_hls'
  );
  assert.equal(
    classifyNativePlaybackError({
      errorKind: 'network',
      currentFormat: 'hls',
      triedHlsFallback: false,
      reconnectAttempt: 1
    }),
    'reconnect'
  );
  assert.equal(
    classifyNativePlaybackError({
      errorKind: 'network',
      currentFormat: 'hls',
      triedHlsFallback: false,
      reconnectAttempt: 3
    }),
    'fatal'
  );
  assert.equal(
    classifyNativePlaybackError({
      errorKind: 'bad_http',
      httpStatus: 403,
      currentFormat: 'hls',
      triedHlsFallback: false,
      reconnectAttempt: 0
    }),
    'fatal'
  );
  assert.equal(computeReconnectDelayMs(0), 700);
  assert.equal(computeReconnectDelayMs(1), 1400);
  assert.equal(computeReconnectDelayMs(2), 2600);
});

