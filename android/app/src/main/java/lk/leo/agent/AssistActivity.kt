package lk.leo.agent

import android.app.Activity
import android.os.Bundle

/** Invisible target of the "assist" gesture: starts LEO listening and closes at once. */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AutoStart.activate(this)
        finish()
    }
}
