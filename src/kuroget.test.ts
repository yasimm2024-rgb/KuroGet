import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

function loadKuroGetCore() {
  const htmlPath = path.resolve(process.cwd(), 'index.html');
  const html = fs.readFileSync(htmlPath, 'utf8');
  const match = html.match(/<script>([\s\S]*?)<\/script>/);
  assert.ok(match, 'index.html must contain an inline script block');

  const noop = () => {};
  const makeEl = () => ({
    textContent: '',
    innerHTML: '',
    value: '',
    src: '',
    alt: '',
    hidden: false,
    disabled: false,
    style: {},
    children: [],
    dataset: {},
    className: '',
    classList: {
      add: noop,
      remove: noop,
      toggle: noop,
      contains: () => false,
    },
    setAttribute: noop,
    getAttribute: () => null,
    appendChild: noop,
    removeChild: noop,
    querySelector: () => makeEl(),
    querySelectorAll: () => [],
    addEventListener: noop,
    focus: noop,
  });

  const storageMap = new Map<string, string>();
  const mockWindow = {
    localStorage: {
      getItem: (k: string) => storageMap.get(k) ?? null,
      setItem: (k: string, v: string) => storageMap.set(k, v),
      removeItem: (k: string) => storageMap.delete(k),
    },
    scrollTo: noop,
    navigator: { vibrate: noop },
    setTimeout: () => 0,
    clearTimeout: noop,
    setInterval: () => 0,
    clearInterval: noop,
    URL,
    Date,
    Math,
    Object,
    Array,
    String,
    Number,
    Boolean,
    JSON,
    encodeURIComponent,
    isFinite,
    isNaN,
    parseInt,
    parseFloat,
    document: {
      documentElement: { setAttribute: noop, removeAttribute: noop },
      body: makeEl(),
      getElementById: () => makeEl(),
      querySelector: () => makeEl(),
      querySelectorAll: () => [],
      createElement: () => makeEl(),
      addEventListener: noop,
    },
    addEventListener: noop,
  } as Record<string, unknown>;

  mockWindow.window = mockWindow;
  const ctx = vm.createContext(mockWindow);
  vm.runInContext(match[1], ctx);

  return {
    core: mockWindow.KuroGetCore as {
      cleanAndExtractUrl: (raw: string) => {
        valid: boolean;
        cleanUrl: string;
        strippedCount: number;
        strippedParams: string[];
      };
      extractMultipleUrls: (raw: string) => {
        urls: Array<{ cleanUrl: string; platform: string; strippedCount: number }>;
        totalStripped: number;
      };
      detectPlatform: (url: string) => string | null;
      parseFileSizeToMB: (sizeText: string) => number;
      formatSizeMB: (mb: number) => string;
      computeStorageBreakdown: (history: Array<{ fileSize?: string; mediaType?: string; format?: string }>) => {
        video: number;
        audio: number;
        image: number;
        total: number;
      };
      filterHistoryItems: (
        items: Array<{ title?: string; platform?: string; format?: string; mediaType?: string; folder?: string; filePath?: string }>,
        opts?: { mediaFilter?: string; folderFilter?: string; query?: string }
      ) => Array<Record<string, unknown>>;
      defaultFolderForType: (mediaType: string) => string;
      addRecentLink: (list: Array<{ url: string; platform: string }>, url: string, platform: string, maxCount?: number) => Array<{ url: string; platform: string }>;
      mergeAutoBatchLinks: (
        existingList: Array<{ cleanUrl: string; platform: string; addedAt?: number }>,
        rawText: string,
        maxCount?: number
      ) => {
        queue: Array<{ cleanUrl: string; platform: string; addedAt?: number }>;
        added: Array<{ cleanUrl: string; platform: string; addedAt?: number }>;
      };
      removeAutoBatchLink: (
        existingList: Array<{ cleanUrl: string; platform: string; addedAt?: number }>,
        cleanUrl: string
      ) => Array<{ cleanUrl: string; platform: string; addedAt?: number }>;
      shouldQueueForWifi: (wifiOnly: boolean, onWifi: boolean) => boolean;
      getPlanCatalog: () => Record<string, { id: string; limitDisplay: string; unit: string; adsRequired: number; features: Array<{ label: string; included: boolean }> }>;
      generateWaveformBars: (seed: string, count?: number) => number[];
      parseDurationToSeconds: (s: string) => number;
      formatClock: (s: number) => string;
      getDailyLimit: (state: Record<string, unknown>, nowMs?: number) => number;
      getRemainingQuota: (state: Record<string, unknown>, nowMs?: number) => number;
      isPassActive: (state: Record<string, unknown>, nowMs?: number) => boolean;
      formatDurationCountdown: (ms: number) => string;
      getTodayKey: (d?: Date) => string;
      sanitizeFilename: (rawTitle: string, ext?: string) => string;
      renameFolderSafely: (
        folders: string[],
        historyList: Array<{ folder?: string; title?: string }>,
        oldName: string,
        newName: string
      ) => { changed: boolean; duplicate?: boolean; folders: string[]; history: Array<{ folder?: string; title?: string }> };
      deleteFolderSafely: (
        folders: string[],
        historyList: Array<{ folder?: string; title?: string }>,
        targetName: string
      ) => { changed: boolean; folders: string[]; history: Array<{ folder?: string; title?: string }> };
      normalizeAccentTheme: (theme: string) => string;
      getLegalDocs: () => Record<string, { title: string; updated?: string; sections: Array<{ heading?: string; body?: string; bullets?: string[] }> }>;
      getQuotaTone: (s: Record<string, unknown>, nowMs?: number) => string;
      shouldShowPassPromo: (s: Record<string, unknown>, nowMs?: number) => boolean;
      shouldShowDownloadsPassStrip: (s: Record<string, unknown>, nowMs?: number) => boolean;
      getPassExpiryAlertAt: (expiresAtMs: number, nowMs?: number) => number;
      getNotificationPrefsPayload: (s: Record<string, unknown>) => { downloads: boolean; dailyReset: boolean; passPromos: boolean };
      getHomeTips: () => string[];
      shouldShowHomeTip: (s: Record<string, unknown>, activeCount?: number, hasOverlay?: boolean) => boolean;
      getSfxProfile: (type: string) => { gain: number; notes: Array<{ fromHz: number; toHz: number; startMs: number; durationMs: number }> } | null;
      shouldPlaySfx: (s: Record<string, unknown>, type: string) => boolean;
      getMediaActionDescriptor: (
        item: { id?: string; mediaType?: string; format?: string },
        playerState?: { activeId?: string | null; isPlaying?: boolean; progressById?: Record<string, number> }
      ) => { mode: string; label: string; icon: string };
      STORAGE_KEY: string;
    },
    bridge: mockWindow.KuroBridge as Record<string, (...args: unknown[]) => void>,
    storageMap,
  };
}

test('cleanAndExtractUrl extracts URL from social caption and strips tracking params', () => {
  const { core } = loadKuroGetCore();
  const res = core.cleanAndExtractUrl(
    'Check this out! https://www.youtube.com/watch?v=kuro123&utm_source=ig&si=abc&fbclid=xyz&feature=share #viral'
  );
  assert.equal(res.valid, true);
  assert.equal(res.cleanUrl, 'https://www.youtube.com/watch?v=kuro123');
  assert.equal(res.strippedCount, 4);
});

test('cleanAndExtractUrl strips Instagram igsh and X s/t params while preserving content params', () => {
  const { core } = loadKuroGetCore();
  const ig = core.cleanAndExtractUrl('https://www.instagram.com/reel/ABC123/?igsh=Mxyz==');
  assert.equal(ig.valid, true);
  assert.equal(ig.cleanUrl, 'https://www.instagram.com/reel/ABC123/');
  assert.equal(ig.strippedCount, 1);

  const x = core.cleanAndExtractUrl('https://x.com/user/status/999?s=20&t=tok&pp=1');
  assert.equal(x.cleanUrl, 'https://x.com/user/status/999');
  assert.equal(x.strippedCount, 3);

  const invalid = core.cleanAndExtractUrl('just plain text without a link');
  assert.equal(invalid.valid, false);
});

test('detectPlatform accurately identifies all supported platforms and direct links', () => {
  const { core } = loadKuroGetCore();
  assert.equal(core.detectPlatform('https://youtu.be/abc'), 'YouTube');
  assert.equal(core.detectPlatform('https://www.tiktok.com/@a/video/1'), 'TikTok');
  assert.equal(core.detectPlatform('https://www.instagram.com/reel/1/'), 'Instagram');
  assert.equal(core.detectPlatform('https://www.snapchat.com/spotlight/1'), 'Snapchat');
  assert.equal(core.detectPlatform('https://x.com/studio/status/1'), 'X / Twitter');
  assert.equal(core.detectPlatform('https://www.facebook.com/watch/?v=1'), 'Facebook');
  assert.equal(core.detectPlatform('https://www.reddit.com/r/pics/1'), 'Reddit');
  assert.equal(core.detectPlatform('https://example.com/clip.mp4'), 'Direct Link');
});

test('quota limits and pass expiry calculate accurately', () => {
  const { core } = loadKuroGetCore();
  const now = 1_700_000_000_000;

  const freeState = { downloadsUsedToday: 3, bonusDownloadsToday: 5, activePassTier: null, passExpiresAt: 0 };
  assert.equal(core.isPassActive(freeState, now), false);
  assert.equal(core.getDailyLimit(freeState, now), 15);
  assert.equal(core.getRemainingQuota(freeState, now), 12);

  const quickActive = { downloadsUsedToday: 4, bonusDownloadsToday: 0, activePassTier: 'quick', passExpiresAt: now + 60_000 };
  assert.equal(core.isPassActive(quickActive, now), true);
  assert.equal(core.getDailyLimit(quickActive, now), 25);
  assert.equal(core.getRemainingQuota(quickActive, now), 21);

  const plusActive = { downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: 'plus', passExpiresAt: now + 60_000 };
  assert.equal(core.getDailyLimit(plusActive, now), 50);
  assert.equal(core.getRemainingQuota(plusActive, now), 40);

  const proActive = { downloadsUsedToday: 99, bonusDownloadsToday: 0, activePassTier: 'pro', passExpiresAt: now + 60_000 };
  assert.equal(core.getDailyLimit(proActive, now), Infinity);
  assert.equal(core.getRemainingQuota(proActive, now), Infinity);

  const expired = { downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: 'pro', passExpiresAt: now - 1000 };
  assert.equal(core.isPassActive(expired, now), false);
  assert.equal(core.getDailyLimit(expired, now), 10);
  assert.equal(core.getRemainingQuota(expired, now), 0);
});

test('formatDurationCountdown formats days, hours, minutes, seconds with padding', () => {
  const { core } = loadKuroGetCore();
  assert.equal(core.formatDurationCountdown((2 * 86400 + 3 * 3600 + 5 * 60 + 9) * 1000), '2d 03h 05m 09s');
  assert.equal(core.formatDurationCountdown((4 * 3600 + 12 * 60 + 7) * 1000), '04h 12m 07s');
  assert.equal(core.formatDurationCountdown(0), '00h 00m 00s');
});

test('KuroBridge handles pass activation and boost persistence end-to-end', () => {
  const { core, bridge, storageMap } = loadKuroGetCore();
  bridge.onRewardedAdComplete('boost', 'boost', true);
  let saved = JSON.parse(storageMap.get(core.STORAGE_KEY) || '{}');
  assert.equal(saved.bonusDownloadsToday, 5);

  bridge.onRewardedAdComplete('pass', 'quick', true);
  saved = JSON.parse(storageMap.get(core.STORAGE_KEY) || '{}');
  assert.equal(saved.passAdProgress.quick, 1);
  assert.equal(saved.activePassTier, null);

  bridge.onRewardedAdComplete('pass', 'quick', true);
  saved = JSON.parse(storageMap.get(core.STORAGE_KEY) || '{}');
  assert.equal(saved.passAdProgress.quick, 0);
  assert.equal(saved.activePassTier, 'quick');
  assert.ok(saved.passExpiresAt > Date.now());
});

test('extractMultipleUrls parses newline-separated URLs, cleans tracking params, and deduplicates', () => {
  const { core } = loadKuroGetCore();
  const raw = [
    'https://www.youtube.com/watch?v=one&si=aaa',
    'check this https://www.tiktok.com/@a/video/123?s=20&t=zz',
    'https://www.youtube.com/watch?v=one&utm_source=x',
    'not a link line',
    'https://www.instagram.com/reel/XYZ/?igsh=123',
  ].join('\n');

  const res = core.extractMultipleUrls(raw);
  assert.equal(res.urls.length, 3);
  assert.equal(res.urls[0].platform, 'YouTube');
  assert.equal(res.urls[0].cleanUrl, 'https://www.youtube.com/watch?v=one');
  assert.equal(res.urls[1].platform, 'TikTok');
  assert.equal(res.urls[1].cleanUrl, 'https://www.tiktok.com/@a/video/123');
  assert.equal(res.urls[2].platform, 'Instagram');
  assert.equal(res.urls[2].cleanUrl, 'https://www.instagram.com/reel/XYZ/');
  assert.equal(res.totalStripped, 4);
});

test('waveform generator and audio duration/clock helpers produce valid deterministic output', () => {
  const { core } = loadKuroGetCore();
  const a = core.generateWaveformBars('track_1', 28);
  const b = core.generateWaveformBars('track_1', 28);
  const c = core.generateWaveformBars('track_2', 28);

  assert.equal(a.length, 28);
  assert.deepEqual(a, b);
  assert.notDeepEqual(a, c);
  assert.ok(a.every((h) => h >= 18 && h <= 100));

  assert.equal(core.parseDurationToSeconds('03:18'), 198);
  assert.equal(core.parseDurationToSeconds('1:02:05'), 3725);
  assert.equal(core.formatClock(0), '0:00');
  assert.equal(core.formatClock(198), '3:18');
});

test('parseFileSizeToMB, formatSizeMB, and computeStorageBreakdown aggregate storage accurately', () => {
  const { core } = loadKuroGetCore();
  assert.equal(core.parseFileSizeToMB('9.4 MB'), 9.4);
  assert.equal(core.parseFileSizeToMB('1.5 GB'), 1536);
  assert.equal(core.parseFileSizeToMB('512 KB'), 0.5);
  assert.equal(core.parseFileSizeToMB('invalid'), 0);
  assert.equal(core.parseFileSizeToMB(''), 0);

  assert.equal(core.formatSizeMB(0), '0 MB');
  assert.equal(core.formatSizeMB(0.5), '512 KB');
  assert.equal(core.formatSizeMB(12.34), '12.3 MB');
  assert.equal(core.formatSizeMB(150.4), '150 MB');
  assert.equal(core.formatSizeMB(1536), '1.50 GB');

  const breakdown = core.computeStorageBreakdown([
    { fileSize: '40 MB', mediaType: 'video', format: '1080p MP4' },
    { fileSize: '8.5 MB', mediaType: 'audio', format: 'Audio MP3' },
    { fileSize: '1.5 MB', mediaType: 'image', format: 'HD Image' },
    { fileSize: '20 MB', mediaType: 'video', format: 'Audio MP3' },
  ]);
  assert.equal(breakdown.video, 40);
  assert.equal(breakdown.audio, 28.5);
  assert.equal(breakdown.image, 1.5);
  assert.equal(breakdown.total, 70);
});

test('defaultFolderForType and filterHistoryItems filter by type, folder, and query', () => {
  const { core } = loadKuroGetCore();
  assert.equal(core.defaultFolderForType('audio'), 'Music');
  assert.equal(core.defaultFolderForType('image'), 'Clips');
  assert.equal(core.defaultFolderForType('video'), 'Watch Later');

  const items = [
    { title: 'Lo-Fi Beats', platform: 'YouTube', format: 'Audio MP3', mediaType: 'audio', folder: 'Music', filePath: 'Downloads/KuroGet/lofi.mp3' },
    { title: 'City Night Reel', platform: 'Instagram', format: '1080p MP4', mediaType: 'video', folder: 'Watch Later', filePath: 'Downloads/KuroGet/city.mp4' },
    { title: 'Studio Shot', platform: 'X / Twitter', format: 'HD Image', mediaType: 'image', folder: 'Clips', filePath: 'Downloads/KuroGet/shot.jpg' },
    { title: 'Workout Mix', platform: 'TikTok', format: 'Audio MP3', mediaType: 'audio', folder: 'Gym', filePath: 'Downloads/KuroGet/mix.mp3' },
  ];

  assert.equal(core.filterHistoryItems(items, { mediaFilter: 'audio' }).length, 2);
  assert.equal(core.filterHistoryItems(items, { folderFilter: 'Music' }).length, 1);
  assert.equal(core.filterHistoryItems(items, { query: 'city' }).length, 1);
  assert.equal(core.filterHistoryItems(items, { mediaFilter: 'audio', folderFilter: 'Gym', query: 'tiktok' }).length, 1);
  assert.equal(core.filterHistoryItems(items, { query: 'missing' }).length, 0);
});

test('KuroBridge.onDownloadComplete persists localAudioUri and default folder for native playback', () => {
  const htmlPath = path.resolve(process.cwd(), 'index.html');
  const html = fs.readFileSync(htmlPath, 'utf8');
  const match = html.match(/<script>([\s\S]*?)<\/script>/);
  assert.ok(match);

  const noop = () => {};
  const els = new Map<string, Record<string, unknown>>();
  const makeEl = (id = '') => {
    const handlers: Record<string, Array<() => void>> = {};
    const el: Record<string, unknown> = {
      id,
      textContent: '',
      innerHTML: '',
      value: '',
      src: '',
      alt: '',
      hidden: false,
      disabled: false,
      style: {},
      children: [],
      dataset: {},
      className: '',
      classList: { add: noop, remove: noop, toggle: noop, contains: () => false },
      setAttribute: noop,
      getAttribute: () => null,
      appendChild: noop,
      removeChild: noop,
      querySelector: () => makeEl(),
      querySelectorAll: () => [makeEl(), makeEl(), makeEl(), makeEl()],
      addEventListener: (ev: string, fn: () => void) => {
        if (!handlers[ev]) handlers[ev] = [];
        handlers[ev].push(fn);
      },
      click: () => (handlers.click || []).forEach((fn) => fn()),
      focus: noop,
    };
    return el;
  };
  const getEl = (id: string) => {
    if (!els.has(id)) els.set(id, makeEl(id));
    return els.get(id)!;
  };

  let capturedId = '';
  let hapticCalls = 0;
  const storageMap = new Map<string, string>();
  const mockWindow: Record<string, unknown> = {
    localStorage: {
      getItem: (k: string) => storageMap.get(k) ?? null,
      setItem: (k: string, v: string) => storageMap.set(k, v),
      removeItem: (k: string) => storageMap.delete(k),
    },
    AndroidBridge: {
      startDownload: (id: string) => { capturedId = id; },
      vibrateLight: () => { hapticCalls += 1; },
    },
    scrollTo: noop,
    navigator: { vibrate: noop },
    setTimeout: () => 0,
    clearTimeout: noop,
    setInterval: () => 0,
    clearInterval: noop,
    URL, Date, Math, Object, Array, String, Number, Boolean, JSON,
    encodeURIComponent, isFinite, isNaN, parseInt, parseFloat,
    document: {
      documentElement: { setAttribute: noop, removeAttribute: noop },
      body: makeEl('body'),
      getElementById: (id: string) => getEl(id),
      querySelector: () => makeEl(),
      querySelectorAll: () => [],
      createElement: () => makeEl(),
      addEventListener: noop,
    },
    addEventListener: noop,
  };
  mockWindow.window = mockWindow;
  vm.runInContext(match[1], vm.createContext(mockWindow));

  const core = mockWindow.KuroGetCore as { STORAGE_KEY: string };
  const bridge = mockWindow.KuroBridge as Record<string, (...args: unknown[]) => void>;

  bridge.onMediaInfoResult({
    cleanUrl: 'https://www.youtube.com/watch?v=audio99',
    platform: 'YouTube',
    title: 'Midnight Synth',
    duration: '03:12',
    mediaType: 'audio',
    sizes: { Best: '7.4 MB', 'Audio MP3': '7.4 MB' },
  });

  // Trigger download via the Download button handler registered in initEvents
  (getEl('download-now-btn').click as () => void)();
  assert.ok(capturedId.startsWith('dl_'));

  const hapticsBefore = hapticCalls;
  bridge.onDownloadComplete(capturedId, 'Downloads/KuroGet/midnight.mp3', '7.4 MB', 'content://media/audio/42');
  const saved = JSON.parse(storageMap.get(core.STORAGE_KEY) || '{}');
  assert.equal(saved.history.length, 1);
  assert.equal(saved.history[0].audioUri, 'content://media/audio/42');
  assert.equal(saved.history[0].folder, 'Music');
  assert.equal(saved.history[0].fileSize, '7.4 MB');
  assert.ok(hapticCalls > hapticsBefore, 'vibrateLight haptic hook should fire on download completion');
});

test('getTodayKey resets on UTC midnight and Turn 4 helpers work accurately', () => {
  const { core } = loadKuroGetCore();
  assert.equal(core.getTodayKey(new Date('2026-12-25T23:59:59.000Z')), '2026-12-25');
  assert.equal(core.getTodayKey(new Date('2026-12-26T00:00:00.000Z')), '2026-12-26');

  assert.equal(core.shouldQueueForWifi(true, false), true);
  assert.equal(core.shouldQueueForWifi(true, true), false);
  assert.equal(core.shouldQueueForWifi(false, false), false);

  let recent = core.addRecentLink([], 'https://youtu.be/a', 'YouTube', 3);
  recent = core.addRecentLink(recent, 'https://youtu.be/b', 'YouTube', 3);
  recent = core.addRecentLink(recent, 'https://youtu.be/a', 'YouTube', 3);
  assert.equal(recent.length, 2);
  assert.equal(recent[0].url, 'https://youtu.be/a');

  const catalog = core.getPlanCatalog();
  assert.equal(catalog.free.limitDisplay, '10');
  assert.equal(catalog.quick.limitDisplay, '25');
  assert.equal(catalog.plus.limitDisplay, '50');
  assert.equal(catalog.pro.limitDisplay, 'Unlimited');
  assert.equal(catalog.free.unit, 'downloads / day');
  assert.ok(catalog.pro.features.every((f) => f.included));
});

test('Turn 5 helpers: filename sanitization, folder management, accent themes, and legal docs', () => {
  const { core } = loadKuroGetCore();

  assert.equal(core.sanitizeFilename('Tokyo Night: 4K / Edit?', '.mp3'), 'Tokyo_Night_4K_Edit.mp3');
  assert.equal(core.sanitizeFilename('   ', '.mp4'), 'kuroget_media.mp4');
  assert.equal(core.sanitizeFilename('***', '.jpg'), 'kuroget_media.jpg');

  const baseFolders = ['General', 'Music', 'Watch Later', 'Clips', 'Travel'];
  const baseHistory = [
    { title: 'Vlog', folder: 'Travel' },
    { title: 'Track', folder: 'Music' },
  ];

  const renamed = core.renameFolderSafely(baseFolders, baseHistory, 'Travel', 'Trips');
  assert.equal(renamed.changed, true);
  assert.ok(renamed.folders.includes('Trips'));
  assert.ok(!renamed.folders.includes('Travel'));
  assert.equal(renamed.history[0].folder, 'Trips');
  assert.equal(renamed.history[1].folder, 'Music');

  assert.equal(core.renameFolderSafely(baseFolders, baseHistory, 'General', 'Root').changed, false);
  const dup = core.renameFolderSafely(baseFolders, baseHistory, 'Travel', 'Music');
  assert.equal(dup.changed, false);
  assert.equal(dup.duplicate, true);

  assert.equal(core.deleteFolderSafely(baseFolders, baseHistory, 'General').changed, false);
  assert.equal(core.deleteFolderSafely(baseFolders, baseHistory, 'Music').changed, false);
  assert.equal(core.deleteFolderSafely(baseFolders, baseHistory, 'Watch Later').changed, false);
  assert.equal(core.deleteFolderSafely(baseFolders, baseHistory, 'Clips').changed, false);

  const deleted = core.deleteFolderSafely(baseFolders, baseHistory, 'Travel');
  assert.equal(deleted.changed, true);
  assert.ok(!deleted.folders.includes('Travel'));
  assert.equal(deleted.history[0].folder, 'General');
  assert.equal(deleted.history[1].folder, 'Music');

  assert.equal(core.normalizeAccentTheme('emerald'), 'emerald');
  assert.equal(core.normalizeAccentTheme('silver'), 'silver');
  assert.equal(core.normalizeAccentTheme('cyan'), 'cyan');
  assert.equal(core.normalizeAccentTheme('invalid'), 'cyan');

  const docs = core.getLegalDocs();
  for (const key of ['privacy', 'terms', 'dmca', 'eula']) {
    assert.ok(docs[key], `Missing legal doc: ${key}`);
    assert.ok(docs[key].title && docs[key].title.length > 0);
    assert.ok(Array.isArray(docs[key].sections) && docs[key].sections.length > 0);
    assert.ok(JSON.stringify(docs[key]).includes('yasimm2024@gmail.com'), `${key} should include contact email`);
  }
});

test('Turn 6 helpers: quota tone, smart pass promo, Downloads strip, expiry alert, and notification prefs', () => {
  const { core } = loadKuroGetCore();
  const now = Date.UTC(2026, 11, 25, 12, 0, 0);
  const today = core.getTodayKey(new Date(now));

  assert.equal(core.getQuotaTone({ downloadsUsedToday: 0, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0 }, now), 'normal');
  assert.equal(core.getQuotaTone({ downloadsUsedToday: 7, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0 }, now), 'low');
  assert.equal(core.getQuotaTone({ downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0 }, now), 'empty');
  assert.equal(core.getQuotaTone({ downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: 'pro', passExpiresAt: now + 10_000 }, now), 'unlimited');

  assert.equal(core.shouldShowPassPromo({ downloadsUsedToday: 2, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0, promoDismissedDate: '' }, now), false);
  assert.equal(core.shouldShowPassPromo({ downloadsUsedToday: 7, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0, promoDismissedDate: '' }, now), true);
  assert.equal(core.shouldShowPassPromo({ downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0, promoDismissedDate: '' }, now), true);
  assert.equal(core.shouldShowPassPromo({ downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: null, passExpiresAt: 0, promoDismissedDate: today }, now), false);
  assert.equal(core.shouldShowPassPromo({ downloadsUsedToday: 10, bonusDownloadsToday: 0, activePassTier: 'quick', passExpiresAt: now + 60_000, promoDismissedDate: '' }, now), false);

  assert.equal(core.shouldShowDownloadsPassStrip({ history: [{}, {}], activePassTier: null, passExpiresAt: 0, downloadsPromoDismissed: false }, now), false);
  assert.equal(core.shouldShowDownloadsPassStrip({ history: [{}, {}, {}], activePassTier: null, passExpiresAt: 0, downloadsPromoDismissed: false }, now), true);
  assert.equal(core.shouldShowDownloadsPassStrip({ history: [{}, {}, {}], activePassTier: null, passExpiresAt: 0, downloadsPromoDismissed: true }, now), false);
  assert.equal(core.shouldShowDownloadsPassStrip({ history: [{}, {}, {}], activePassTier: 'plus', passExpiresAt: now + 60_000, downloadsPromoDismissed: false }, now), false);

  assert.equal(core.getPassExpiryAlertAt(now + 3 * 3600_000, now), now + 2 * 3600_000);
  assert.equal(core.getPassExpiryAlertAt(now + 30 * 60_000, now), 0);
  assert.equal(core.getPassExpiryAlertAt(now - 1000, now), 0);

  const p1 = core.getNotificationPrefsPayload({});
  assert.equal(p1.downloads, true);
  assert.equal(p1.dailyReset, false);
  assert.equal(p1.passPromos, true);
  const p2 = core.getNotificationPrefsPayload({ notifyDownloads: false, notifyDailyReset: true, notifyPassPromos: false });
  assert.equal(p2.downloads, false);
  assert.equal(p2.dailyReset, true);
  assert.equal(p2.passPromos, false);

  const tips = core.getHomeTips();
  assert.ok(Array.isArray(tips) && tips.length >= 10);
  assert.ok(tips.every((t) => typeof t === 'string' && t.startsWith('Tip:')));
  assert.equal(core.shouldShowHomeTip({ history: [] }, 0, false), false);
  assert.equal(core.shouldShowHomeTip({ history: [{}] }, 0, false), false);
  assert.equal(core.shouldShowHomeTip({ history: [] }, 1, false), true);
  assert.equal(core.shouldShowHomeTip({ history: [{}] }, 2, false), true);
  assert.equal(core.shouldShowHomeTip({ history: [] }, 1, true), false);

  const clickProfile = core.getSfxProfile('click');
  const completeProfile = core.getSfxProfile('complete');
  const unlockProfile = core.getSfxProfile('unlock');
  assert.ok(clickProfile && clickProfile.notes.length === 1 && clickProfile.gain > 0 && clickProfile.gain < 0.1);
  assert.ok(completeProfile && completeProfile.notes.length === 2 && completeProfile.notes[1].fromHz > completeProfile.notes[0].fromHz);
  assert.ok(unlockProfile && unlockProfile.notes.length === 3);
  assert.equal(core.getSfxProfile('unknown'), null);
  assert.equal(core.shouldPlaySfx({}, 'click'), true);
  assert.equal(core.shouldPlaySfx({ soundEffects: true }, 'complete'), true);
  assert.equal(core.shouldPlaySfx({ soundEffects: false }, 'complete'), false);
  assert.equal(core.shouldPlaySfx({ soundEffects: true }, 'unknown'), false);
});

test('Auto-Batch Queue helpers merge, deduplicate, cap, and remove links cleanly', () => {
  const { core } = loadKuroGetCore();
  const r1 = core.mergeAutoBatchLinks([], 'https://www.youtube.com/watch?v=abc123&utm_source=x', 3);
  assert.equal(r1.queue.length, 1);
  assert.equal(r1.added.length, 1);
  assert.equal(r1.queue[0].platform, 'YouTube');
  assert.ok(!r1.queue[0].cleanUrl.includes('utm_source'));

  const r2 = core.mergeAutoBatchLinks(
    r1.queue,
    'https://www.youtube.com/watch?v=abc123\nhttps://www.tiktok.com/@demo/video/2\nhttps://www.instagram.com/reel/xyz/',
    3
  );
  assert.equal(r2.added.length, 2);
  assert.equal(r2.queue.length, 3);

  const r3 = core.mergeAutoBatchLinks(r2.queue, 'https://x.com/user/status/999', 3);
  assert.equal(r3.added.length, 0);
  assert.equal(r3.queue.length, 3);

  const removed = core.removeAutoBatchLink(r3.queue, r2.queue[1].cleanUrl);
  assert.equal(removed.length, 2);
  assert.ok(removed.every((item: { cleanUrl: string }) => item.cleanUrl !== r2.queue[1].cleanUrl));

  assert.equal(core.getMediaActionDescriptor({ id: 'a1', mediaType: 'audio' }, { activeId: null, isPlaying: false, progressById: {} }).label, 'Play');
  assert.deepEqual(
    { ...core.getMediaActionDescriptor({ id: 'a1', mediaType: 'audio' }, { activeId: 'a1', isPlaying: true, progressById: { a1: 0.25 } }) },
    { mode: 'pause', label: 'Pause', icon: 'pause' }
  );
  assert.deepEqual(
    { ...core.getMediaActionDescriptor({ id: 'a1', mediaType: 'audio' }, { activeId: 'a1', isPlaying: false, progressById: { a1: 0.42 } }) },
    { mode: 'resume', label: 'Resume', icon: 'play' }
  );
  assert.equal(
    core.getMediaActionDescriptor({ id: 'a1', mediaType: 'audio' }, { activeId: 'a1', isPlaying: false, progressById: { a1: 0 } }).label,
    'Play'
  );
  assert.equal(
    core.getMediaActionDescriptor({ id: 'a2', mediaType: 'audio' }, { activeId: 'a1', isPlaying: true, progressById: { a1: 0.4 } }).label,
    'Play'
  );
  assert.equal(core.getMediaActionDescriptor({ id: 'v1', mediaType: 'video' }, {}).label, 'Play');
  assert.equal(core.getMediaActionDescriptor({ id: 'i1', mediaType: 'image' }, {}).label, 'Open Image');
});

