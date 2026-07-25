package com.wangzexiang.quncang.storage

enum class MediaDestinationKind { PHOTO, VIDEO, DOCUMENT }

enum class MediaStoreCollection { IMAGES, VIDEOS, DOWNLOADS }

data class MediaDestination(
    val collection: MediaStoreCollection,
    val relativePath: String,
) {
    init {
        require(relativePath.isNotBlank())
        require(!relativePath.startsWith('/') && !relativePath.contains(".."))
    }
}

/** Maps product media types to scoped-storage collections without requesting library access. */
class MediaDestinationPolicy(
    private val albumName: String = DEFAULT_ALBUM_NAME,
) {
    init {
        require(albumName.isNotBlank())
        require('/' !in albumName && '\\' !in albumName && !albumName.contains(".."))
    }

    fun destination(kind: MediaDestinationKind, mimeType: String): MediaDestination {
        val normalizedMime = mimeType.trim().lowercase()
        require(MIME_TYPE.matches(normalizedMime))
        return when (kind) {
            MediaDestinationKind.PHOTO -> {
                require(normalizedMime.startsWith("image/"))
                MediaDestination(MediaStoreCollection.IMAGES, "$PICTURES/$albumName")
            }
            MediaDestinationKind.VIDEO -> {
                require(normalizedMime.startsWith("video/"))
                MediaDestination(MediaStoreCollection.VIDEOS, "$MOVIES/$albumName")
            }
            MediaDestinationKind.DOCUMENT ->
                MediaDestination(MediaStoreCollection.DOWNLOADS, "$DOWNLOADS/$albumName")
        }
    }

    private companion object {
        const val DEFAULT_ALBUM_NAME = "群藏"
        // These are Android's stable Environment directory wire values. Keeping the policy pure
        // also makes collection routing testable without a device or Robolectric.
        const val PICTURES = "Pictures"
        const val MOVIES = "Movies"
        const val DOWNLOADS = "Download"
        val MIME_TYPE = Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")
    }
}
