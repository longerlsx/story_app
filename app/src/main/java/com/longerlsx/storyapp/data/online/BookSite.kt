package com.longerlsx.storyapp.data.online

import java.io.File

data class SiteHit(
    val siteId: String,
    val detailUrl: String,
    val title: String,
    val author: String?,
    val complete: Boolean? = null,
    val sizeLabel: String? = null,
)

interface BookSite {
    val id: String
    suspend fun search(query: String): List<SiteHit>
    suspend fun candidates(hit: SiteHit): List<String>
    suspend fun download(url: String, file: File, onBytes: (Long, Long?) -> Unit)
}
