package chat.convert.shared.network

import kotlin.test.Test
import kotlin.test.assertEquals

class MediaGatewayTest {
    private val base = "https://46.8.103.46:28443"
    private val home = "https://153.76.208.62:18443"
    private val media = "https://153.76.208.62:18443/api/v1/media/convert-media/a.jpg?expires=1&signature=x"

    @Test
    fun relaysHistoricalHomeMediaThroughGateway() {
        assertEquals(
            "$base/api/v1/gateway/home-1/media/convert-media/a.jpg?expires=1&signature=x",
            rewriteMediaThroughGateway(media, base, "home-1", home),
        )
    }

    @Test
    fun keepsDirectAndGatewayPrefixedUrlsUnchanged() {
        assertEquals(media, rewriteMediaThroughGateway(media, base, null, home))
        val prefixed = "$base/api/v1/gateway/home-1/media/convert-media/a.jpg"
        assertEquals(prefixed, rewriteMediaThroughGateway(prefixed, base, "home-1", home))
        val foreign = "https://cdn.example/api/v1/media/a.jpg"
        assertEquals(foreign, rewriteMediaThroughGateway(foreign, base, "home-1", home))
    }

    @Test
    fun rewritesSameGatewayHostWithoutPrefix() {
        val directGatewayMedia = "$base/api/v1/media/convert-media/b.png"
        assertEquals(
            "$base/api/v1/gateway/home-1/media/convert-media/b.png",
            rewriteMediaThroughGateway(directGatewayMedia, base, "home-1", home),
        )
    }
}
