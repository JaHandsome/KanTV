'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const main = path.resolve(__dirname, '../../../../../../main');
const assets = path.join(main, 'assets/kantv-gecko-mirror');

function muteAcrossReopens() {
  const source = fs.readFileSync(path.join(main, 'java/com/kantv/app/playback/WebPlaybackPreloader.kt'), 'utf8');
  const literal = source.split('const val MUTE_INSTALL_SCRIPT =')[1].split('\n}')[0];
  const script = vm.runInNewContext(literal).replace(/^javascript:/, '');
  let observers = 0, timers = 0;
  const video = { muted: false };
  const context = vm.createContext({
    window: {},
    document: { documentElement: {}, querySelectorAll: () => [video] },
    MutationObserver: class { observe() { observers++; } },
    setInterval() { timers++; },
  });
  for (let i = 0; i < 3; i++) {
    vm.runInContext(script, context);
    assert.equal(video.muted, true);
    context.window.__kantvPreloadMute = 0;
    video.muted = false;
  }
  assert.equal(observers, 1, 'PW-04 accumulating observers');
  assert.equal(timers, 1);
}

function manifestRestrictsYicaiToTv() {
  const manifest = JSON.parse(fs.readFileSync(path.join(assets, 'manifest.json'), 'utf8'));
  const matches = manifest.content_scripts.find(s => s.js.includes('bridge.js')).matches;
  assert.deepEqual(matches.filter(m => m.includes('yicai')), ['https://www.yicai.com/tv*']);
}

for (const test of [muteAcrossReopens, manifestRestrictsYicaiToTv]) {
  try {
    test();
    console.log('PASS', test.name);
  } catch (error) {
    console.error('FAIL', test.name, error.message.split('\n')[0], 'actual=' + error.actual, 'expected=' + error.expected);
    process.exitCode = 1;
  }
}
