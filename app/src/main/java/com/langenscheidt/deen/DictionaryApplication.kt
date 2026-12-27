package com.langenscheidt.deen

import android.app.Application
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Inject

@HiltAndroidApp
class DictionaryApplication : Application() {
    lateinit var diagnostics: DiagnosticsLog
        private set

    @Inject lateinit var dictionary: DictionaryStore

    /** Before onCreate, so a crash while Hilt builds the graph is recorded too. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        diagnostics = DiagnosticsLog(File(base.filesDir, "diagnostics"))
        diagnostics.installCrashHandler()
    }

    override fun onCreate() {
        super.onCreate()
        diagnostics.log("app started")
        dictionary.start()
    }
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    fun diagnostics(app: Application): DiagnosticsLog = (app as DictionaryApplication).diagnostics
}
