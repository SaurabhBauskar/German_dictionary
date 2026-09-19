package com.langenscheidt.deen

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/**
 * PLACEHOLDER — Gate 0 scaffolding, replaced in Phase 3.
 *
 * Exists only so the manifest resolves and the toolchain can be proven end to
 * end. Phase 3 adds here: the crash handler that writes to app-private storage
 * and surfaces on next launch, and the log ring buffer the Diagnostics screen
 * reads. Both are non-optional under sideloaded distribution, because there is
 * no logcat and an unreported crash is an unreportable one.
 */
@HiltAndroidApp
class DictionaryApplication : Application()
