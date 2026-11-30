package dev.vis.hdr

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.vis.hdr.ui.HdrApp
import dev.vis.hdr.ui.HdrViewModel

class MainActivity : ComponentActivity() {
    private val vm: HdrViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG && (intent?.getBooleanExtra("demo", false) == true || debugProp("debug.hdrify.demo") == "1")) vm.enableDemo()
        if (savedInstanceState == null) handle(intent)
        setContent { HdrApp(vm) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** Debug builds: reads `adb shell setprop` values (README screenshot mode). */
    private fun debugProp(key: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as String
    }.getOrNull()

    /** Videos and photos shared to the app ("Share → HDRify") or opened with it. */
    private fun handle(intent: Intent?) {
        intent ?: return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        uri?.let(vm::open)
    }
}
