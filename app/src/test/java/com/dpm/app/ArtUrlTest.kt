package com.dpm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtUrlTest {

    @Test
    fun normalizeImageUrl_convertsGitHubBlobTrimsAndPassesOthersThrough() {
        assertEquals(
            "https://raw.githubusercontent.com/DinoCDX/discord-presence-manager/main/docs/assets/icon-512.png",
            normalizeImageUrl("  https://github.com/DinoCDX/discord-presence-manager/blob/main/docs/assets/icon-512.png  ")
        )
        assertEquals(
            "https://cdn.example.com/art/cover.webp",
            normalizeImageUrl("  https://cdn.example.com/art/cover.webp  ")
        )
        assertEquals(
            "https://github.com/DinoCDX/repo",
            normalizeImageUrl("https://github.com/DinoCDX/repo")
        )
    }

    @Test
    fun imageUrlProblem_validatesSchemeAndExtensionsAfterStrippingQueryAndHash() {
        for (ext in listOf("png", "jpg", "jpeg", "gif", "webp", "avif")) {
            assertNull(
                "Expected valid for .$ext",
                imageUrlProblem("https://example.com/image.$ext?size=512#top")
            )
            assertNull(
                "Expected valid for uppercase .$ext",
                imageUrlProblem("https://example.com/IMAGE.${ext.uppercase()}")
            )
        }
        assertNull(
            imageUrlProblem("https://github.com/user/repo/blob/main/pic.png?raw=true")
        )

        val missingHttps = imageUrlProblem("http://example.com/image.png")
        assertNotNull(missingHttps)
        assertTrue(missingHttps!!.contains("https://"))

        val badExt = imageUrlProblem("https://example.com/page.html?img=pic.png")
        assertNotNull(badExt)
        assertTrue(badExt!!.contains(".png"))

        assertNotNull(imageUrlProblem("not-a-url"))
    }

    @Test
    fun validId_andValidAppId_require17To20Digits() {
        val valid = listOf("1".repeat(17), "1".repeat(18), "1".repeat(19), "1".repeat(20))
        val invalid = listOf("", "1".repeat(16), "1".repeat(21), "1234567890123456a", " 123456789012345678 ")

        for (id in valid) {
            assertTrue("Expected Art.validId($id) == true", Art.validId(id))
            assertTrue("Expected DiscordPayload.validAppId($id) == true", DiscordPayload.validAppId(id))
        }
        for (id in invalid) {
            assertFalse("Expected Art.validId('$id') == false", Art.validId(id))
            assertFalse("Expected DiscordPayload.validAppId('$id') == false", DiscordPayload.validAppId(id))
        }
    }
}
