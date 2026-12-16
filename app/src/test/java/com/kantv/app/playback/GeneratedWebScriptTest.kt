package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/** Run the actual Kotlin-generated page scripts against deterministic DOM and timer inputs. */
class GeneratedWebScriptTest {
    private fun execute(script: String, scenario: String) {
        val node = ProcessBuilder(
            "node", "-e",
            """
            const assert = require('node:assert/strict');
            const vm = require('node:vm');
            const source = require('node:fs').readFileSync(0, 'utf8').replace(/^javascript:/, '');
            const window = { postMessage() {} };
            const timers = [];
            const context = vm.createContext({ window, setInterval: f => timers.push(f), clearInterval() {} });
            function inject() { return vm.runInContext(source, context); }
            $scenario
            """.trimIndent(),
        ).redirectErrorStream(true).start()
        node.outputStream.bufferedWriter().use { it.write(script) }
        val output = node.inputStream.bufferedReader().readText()
        assertEquals(output, 0, node.waitFor())
    }

    @Test
    fun labelFallsBackAfterThirtyMissesAndClicksOnlyOnce() {
        execute(NativePagePrepareScript.build("CCTV1", "video", false), """
            let clicks = 0;
            const item = { textContent: 'CCTV1 综合', click() { clicks++; } };
            const video = { paused: false, readyState: 4, getBoundingClientRect: () => ({ width: 1, height: 1 }) };
            window.getComputedStyle = () => ({});
            context.document = { querySelectorAll: s => s === 'video' ? [video] : [item] };
            let cleared = false;
            context.clearInterval = () => { cleared = true; };
            const facts = [];
            window.postMessage = m => { if (m.__kantvLabelState) facts.push(m.__kantvLabelState); };
            inject();
            for (let i = 0; i < 30; i++) timers[0]();
            assert.equal(clicks, 0);
            assert.equal(cleared, false);
            video.readyState = 2;
            timers[0]();
            assert.equal(clicks, 1);
            item.textContent = 'CCTV1';
            for (let i = 0; i < 5; i++) timers[0]();
            assert.equal(clicks, 1);
            video.readyState = 4;
            timers[0]();
            assert.equal(cleared, true);
            assert.deepEqual(facts.map(f => [f.found, f.clicked]), [[true, false], [true, true]]);
        """)
    }

    @Test
    fun loginScriptNeverReplacesTheDocumentWithItsReturnValue() {
        execute(OfficialWebLoginPolicy.LOGIN_SCRIPT, """
            let opened = 0;
            window.ShowUserLogin = () => { opened++; return 'result'; };
            assert.equal(inject(), undefined);
            assert.equal(opened, 1);
        """)
    }

    @Test
    fun reinjectionKeepsOneMediaSourceWrapperAndFlushTimer() {
        execute(MseMirrorScript.geckoInstallScript("http://127.0.0.1:1234/offer"), """
            context.MediaSource = class { addSourceBuffer() { return { appendBuffer() {} }; } };
            const original = context.MediaSource.prototype.addSourceBuffer;
            inject();
            const wrapped = context.MediaSource.prototype.addSourceBuffer;
            assert.notEqual(original, wrapped);
            inject();
            assert.equal(context.MediaSource.prototype.addSourceBuffer, wrapped);
            assert.equal(timers.length, 1);
        """)
    }

    @Test
    fun adoptedMirrorStaysMutedAndNativePageRestoresAudio() {
        for (strategy in GeckoPlaybackStrategy.entries) {
            execute(strategy.adoptedAudioScript(), """
                const video = { muted: ${!strategy.usesMseMirror} };
                context.document = { querySelectorAll: () => [video] };
                assert.equal(inject(), undefined);
                assert.equal(video.muted, ${strategy.usesMseMirror});
                assert.equal(Boolean(window.__kantvPreloadMute), video.muted);
            """)
        }
    }
}
