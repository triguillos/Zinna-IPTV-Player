package com.triguisoft.iptvplayer

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Sabe qué pantalla está delante y busca actualizaciones cada vez que se abre la app, aunque siguiera en memoria. */
class App : Application(), Application.ActivityLifecycleCallbacks {
    companion object {
        /** Pantalla visible donde se puede preguntar; nunca encima de un vídeo. */
        var front: Activity? = null
            private set
        var checkPending = false
    }

    private var started = 0
    private var rotating = false

    override fun onCreate() { super.onCreate(); registerActivityLifecycleCallbacks(this) }

    override fun onActivityStarted(a: Activity) {
        if (started++ == 0 && !rotating) checkPending = true
        rotating = false
    }
    override fun onActivityStopped(a: Activity) { started--; if (started == 0) rotating = a.isChangingConfigurations }
    override fun onActivityResumed(a: Activity) {
        if (a is PlayerActivity || a is LoginActivity) return
        front = a
        a.window.decorView.post { if (front === a && !a.isFinishing) Pending.ask(a) }
        // Tras el arranque: si la pantalla se cierra enseguida (falta la cuenta), espera a la siguiente
        a.window.decorView.post { if (checkPending && front === a && !a.isFinishing) { checkPending = false; Updater.checkOnOpen(a) } }
    }
    override fun onActivityPaused(a: Activity) { if (front === a) front = null }
    override fun onActivityCreated(a: Activity, b: Bundle?) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) = Updater.onDestroyed(a)
}
