package com.nuvio.tank

data class PlaybackSessionPayload(
    val id: Long,
    val streams: List<StreamItem>,
    val episodes: List<EpisodeItem> = emptyList(),
    val liveChannels: List<LiveChannel> = emptyList(),
    val liveChannelIndex: Int = 0,
    val externalSubs: List<ExternalSubtitle> = emptyList(),
    val youtubeVideoId: String? = null,
    val relatedYouTubeVideos: List<YouTubeVideoItem> = emptyList()
)

object PlaybackSessionStore {
    private var nextId = 1L

    @Volatile
    private var current: PlaybackSessionPayload? = null

    @Synchronized
    fun put(
        streams: List<StreamItem>,
        episodes: List<EpisodeItem> = emptyList(),
        liveChannels: List<LiveChannel> = emptyList(),
        liveChannelIndex: Int = 0,
        externalSubs: List<ExternalSubtitle> = emptyList(),
        youtubeVideoId: String? = null,
        relatedYouTubeVideos: List<YouTubeVideoItem> = emptyList()
    ): Long {
        val id = nextId++
        current = PlaybackSessionPayload(
            id = id,
            streams = streams,
            episodes = episodes,
            liveChannels = liveChannels,
            liveChannelIndex = liveChannelIndex,
            externalSubs = externalSubs,
            youtubeVideoId = youtubeVideoId,
            relatedYouTubeVideos = relatedYouTubeVideos
        )
        return id
    }

    fun get(id: Long): PlaybackSessionPayload? {
        val payload = current
        return if (payload != null && payload.id == id) payload else null
    }
}
