package com.modularhub.app

import com.modularhub.app.core.CoreChannels
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private var coreChannels: CoreChannels? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        coreChannels = CoreChannels(this, flutterEngine.dartExecutor.binaryMessenger).also { it.start() }
    }

    override fun onDestroy() {
        coreChannels?.dispose()
        coreChannels = null
        super.onDestroy()
    }
}
