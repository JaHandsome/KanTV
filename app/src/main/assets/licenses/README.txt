KanTV third-party runtime notices

KanTV itself is licensed under MIT. Third-party components retain their own
licenses. The project license does not relicense those components.

runtime-components.txt lists all resolved releaseRuntimeClasspath inputs;
runtime-components.json binds their exact artifact hashes, declared licenses,
POM evidence, and preserved archive notices. R8 may remove unused classes;
the list intentionally accounts for every resolved runtime input.

Apache-2.0: AndroidX-Media3-Apache-2.0.txt plus the original notices in
runtime-notices/. This includes Kotlin, coroutines, Guava, JSpecify,
and the AndroidX / Media3 components identified in the runtime index.

FFmpeg audio decoding fallback: FFmpeg-LGPL-2.1.txt and
media3-ffmpeg-notice.txt identify fixed sources, configuration and the unchanged
r2 source/relink archive. FFmpeg is LGPL-2.1-or-later; the Media3 wrapper is
Apache-2.0. Static NDK libc++ and other applicable native/toolchain notices are
preserved in full in runtime-notices/NDK-r28c-NOTICE.txt and
runtime-notices/NDK-r28c-NOTICE.toolchain.txt.

You may modify FFmpeg and relink/recombine it with the application. KanTV does
not impose a restriction on reverse engineering needed to debug modifications
under the applicable LGPL terms. Obtain the exact APK's KanTV source archive,
the r2 corresponding-source archive, and tools/apk_distribution/ from the same
release materials. Instructions are in tools/apk_distribution/README.md.
Use your own signing key for a modified APK. Android will not allow it to update
an installation signed by a different key. Android users on the same device share
the package identity. Use a separate test device or fresh emulator where no user
has the same package installed; do not erase existing data or overwrite a
household stable installation.

All original third-party license notices and disclaimers remain applicable.
