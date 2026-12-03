package com.modularhub.app.modules

import android.content.Context
import java.io.InputStream

class AssetCatalogSource(
    private val context: Context,
    private val assetRoot: String = "catalog",
) : CatalogSource {
    override fun loadCatalog(): ModuleCatalog {
        val json = context.assets.open("$assetRoot/catalog.json").bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        return CatalogParser.parse(json)
    }

    override fun openPackage(entry: CatalogPackage): InputStream {
        PackagePathValidator.requireValid(entry.file)
        return context.assets.open("$assetRoot/${entry.file}")
    }
}
