package com.modularhub.app.core

import org.json.JSONException
import org.json.JSONObject

internal object BundledModuleUpdatePolicy {
    fun shouldReplaceInstalledModule(installedManifestJson: String?, bundledManifestJson: String): Boolean {
        val bundledVersion = JSONObject(bundledManifestJson).getString("version")
        if (installedManifestJson == null) return true
        val installedVersion = try {
            JSONObject(installedManifestJson).getString("version")
        } catch (e: JSONException) {
            return true
        }
        return installedVersion != bundledVersion
    }
}
