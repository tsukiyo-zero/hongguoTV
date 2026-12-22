// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.*

/** 统一计算首页续播、榜单进度和收藏标签，不持有页面控件。 */
internal class CatalogProgress(
    private val library: Library,
    private val cloudAccount: AccountController,
) {
    private fun viewingHint(id: String) = ViewingHint.latest(
        library.progress(id)?.let { ViewingHint.local(it, library.watched(id)) },
        cloudAccount.progress(id)?.let { ViewingHint.cloud(it) },
    )

    fun cardProgress(series: Series) =
        if (library.watched(series.id)) "整剧已看完" else viewingHint(series.id)?.badge.orEmpty()

    fun latestResume(): ViewingHint? =
        (library.history().asSequence().map { it.series.id } +
            cloudAccount.historyRows().asSequence().map { it.series.id })
            .distinct()
            .filterNot { library.watched(it) }
            .mapNotNull(::viewingHint)
            .filterNot { it.finished }
            .maxByOrNull { it.updatedAt }

    fun collectionEpisodeLabel(series: Series, remote: Boolean, pending: Boolean): String {
        val cloud = if (remote) cloudAccount.progress(series.id) else null
        val local = if (!remote) library.progress(series.id) else null
        val update = if (!remote) library.favoriteUpdate(series.id) else null
        val total =
            maxOf(
                EpisodeSummary.total(series.badge),
                EpisodeSummary.total(cloud?.series?.badge.orEmpty()),
                EpisodeSummary.total(local?.series?.badge.orEmpty()),
                cloud?.episodeCount ?: 0,
                update?.total ?: 0,
            )
        return EpisodeSummary.label(
            total,
            cloud?.episodeIndex ?: local?.episodeIndex,
            account = remote,
            ready = cloudAccount.historyReady,
            loading = cloudAccount.historyLoading,
            markedWatched = !remote && library.watched(series.id),
            pending = pending,
            added = update?.added ?: 0,
        )
    }
}
