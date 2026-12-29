package kindee.wear

import android.app.Application

class KindeeApp : Application() {
    val repo by lazy { Repo(this) }

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }
}
