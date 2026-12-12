package com.revenurat.kit.android

import android.app.Application
import android.content.Context
import androidx.annotation.MainThread
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.revenurat.kit.Config
import com.revenurat.kit.KitStorage
import com.revenurat.kit.RevenuRatKit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first

/** The kit for native Android apps: RevenuRat (the owner's purchase backend, not RevenueCat) over Play Billing. */
object RevenuRat {
    @Volatile
    private var configured: RevenuRatKit? = null

    /** Once per process, from `Application.onCreate`; a second call throws. */
    @MainThread
    fun configure(application: Application, config: Config): RevenuRatKit = synchronized(this) {
        check(configured == null) { "RevenuRat.configure was already called" }
        // One coroutine at a time: the core keeps its state unlocked (RevenuRatKit).
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        // The stub (enabled = false) never touches Play Billing.
        val store = if (config.enabled) PlayStore(application) else null
        val kit = RevenuRatKit(config, store, DataStoreStorage(application), scope)
        ProcessLifecycleOwner.get().lifecycle.addObserver(ForegroundObserver(kit))
        configured = kit
        kit
    }

    val kit: RevenuRatKit
        get() = configured ?: error("Call RevenuRat.configure(application, config) first")
}

/** Every return to the foreground flushes the queue and refreshes; launch is the kit's own start. */
private class ForegroundObserver(private val kit: RevenuRatKit) : DefaultLifecycleObserver {
    private var launched = false

    override fun onStart(owner: LifecycleOwner) {
        if (launched) kit.onForeground() else launched = true
    }
}

internal class DataStoreStorage(context: Context) : KitStorage {
    private val store = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        produceFile = { context.preferencesDataStoreFile("revenurat") },
    )

    override suspend fun read(key: String): String? = store.data.first()[stringPreferencesKey(key)]

    override suspend fun write(key: String, value: String?) {
        store.edit { if (value == null) it.remove(stringPreferencesKey(key)) else it[stringPreferencesKey(key)] = value }
    }
}
