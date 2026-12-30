package dev.ashigaru

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateTest {
    @Test
    fun readsTheApkAssetFromTheReleaseJson() {
        val json = """
            {"tag_name":"android-latest","assets":[
              {"name":"notes.txt","browser_download_url":"https://example.com/notes.txt","size":3},
              {"name":"ashigaru-286.apk","browser_download_url":"https://github.com/VoidDeficit/Ashigaru/releases/download/android-latest/ashigaru-286.apk","size":134831875}
            ]}
        """.trimIndent()
        val rel = parseLatestRelease(json)
        assertEquals(
            ReleaseApk(
                286L, "0.1.286",
                "https://github.com/VoidDeficit/Ashigaru/releases/download/android-latest/ashigaru-286.apk", 134831875L,
            ),
            rel,
        )
    }

    @Test
    fun ignoresReleasesWithoutAnApk() {
        assertNull(parseLatestRelease("""{"tag_name":"android-latest","assets":[]}"""))
        assertNull(parseLatestRelease("""{"assets":[{"name":"other.apk","browser_download_url":"https://example.com/x"}]}"""))
        assertNull(parseLatestRelease("not json"))
        assertNull(parseLatestRelease("""{"message":"Not Found"}"""))
    }
}
