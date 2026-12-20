package com.lis.spotify.domain

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

class SpotifyJsonCompatibilityTest {
  private val mapper = jacksonObjectMapper()

  @Test
  fun `token refresh payload accepts absent refresh token and local user ID`() {
    val token =
      mapper.readValue(
        """{"access_token":"access","token_type":"Bearer","scope":"user-top-read","expires_in":3600}""",
        AuthToken::class.java,
      )

    assertEquals("access", token.access_token)
    assertEquals(3600, token.expires_in)
    assertNull(token.refresh_token)
    assertNull(token.clientId)
  }

  @Test
  fun `playlist payload ignores extra Spotify fields and keeps JSON field names`() {
    val playlists =
      mapper.readValue(
        """{"items":[{"id":"playlist-id","name":"Top songs","public":true}],"next":null,"total":1}""",
        Playlists::class.java,
      )

    assertEquals("playlist-id", playlists.items.single().id)
    assertNull(playlists.next)
    val serialized = mapper.readTree(mapper.writeValueAsString(playlists))
    assertEquals("Top songs", serialized["items"][0]["name"].asString())
  }

  @Test
  fun `playlist items accept current item and legacy track fields`() {
    val track =
      """{"id":"track-id","name":"Song","artists":[],"album":{"id":"album-id","name":"Album","artists":[]}}"""
    for (field in listOf("item", "track")) {
      val response =
        mapper.readValue(
          """{"items":[{"$field":$track}],"next":null}""",
          PlaylistTracks::class.java,
        )
      assertEquals("track-id", response.items.single().track?.id)
    }
  }
}
