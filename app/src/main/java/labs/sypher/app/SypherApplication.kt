package labs.sypher.app

import android.app.Application
import labs.sypher.app.di.AppContainer
import labs.sypher.app.di.DefaultAppContainer

class SypherApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized) {
            container.onTrimMemory(level)
        }
    }
}
