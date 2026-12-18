/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The Discover catalog cache (Kristin 2026-12-14): a fresh
 * cache serves with zero network, a stale one revalidates
 * conditionally, 304 reuses the body, 200 replaces it, and
 * failures fall back to the stale cache.
 */
class RelayStickerCatalogCacheTest {

    private val entry = CatalogCacheEntry(
        body = """{"packs":[]}""",
        fetchedAtMs = 1_000_000L,
        etag = "\"abc\"",
    )

    @Test
    fun `fresh cache is served with no network`() {
        val decision = catalogFetchDecision(
            entry,
            nowMs = entry.fetchedAtMs + CATALOG_CACHE_TTL_MS - 1,
            force = false,
        )
        assertThat(decision).isEqualTo(CatalogFetchDecision.UseCache(entry))
    }

    @Test
    fun `cache at the ttl boundary revalidates conditionally`() {
        val decision = catalogFetchDecision(
            entry,
            nowMs = entry.fetchedAtMs + CATALOG_CACHE_TTL_MS,
            force = false,
        )
        assertThat(decision).isEqualTo(CatalogFetchDecision.Revalidate(entry))
    }

    @Test
    fun `force revalidates even a fresh cache`() {
        val decision = catalogFetchDecision(
            entry,
            nowMs = entry.fetchedAtMs + 1,
            force = true,
        )
        assertThat(decision).isEqualTo(CatalogFetchDecision.Revalidate(entry))
    }

    @Test
    fun `no cache fetches fresh`() {
        assertThat(catalogFetchDecision(null, nowMs = 0L, force = false))
            .isEqualTo(CatalogFetchDecision.FetchFresh)
        assertThat(catalogFetchDecision(null, nowMs = 0L, force = true))
            .isEqualTo(CatalogFetchDecision.FetchFresh)
    }

    @Test
    fun `stale cache without an etag cannot revalidate`() {
        val noEtag = entry.copy(etag = null)
        val decision = catalogFetchDecision(
            noEtag,
            nowMs = entry.fetchedAtMs + CATALOG_CACHE_TTL_MS,
            force = false,
        )
        assertThat(decision).isEqualTo(CatalogFetchDecision.FetchFresh)
        // But a fresh one is still served from cache.
        assertThat(
            catalogFetchDecision(noEtag, nowMs = entry.fetchedAtMs, force = false),
        ).isEqualTo(CatalogFetchDecision.UseCache(noEtag))
    }

    @Test
    fun `pack without a cover falls back to first-frame art`() {
        // Animated packs have no uploaded cover: cover_url is
        // null and Discover showed no icon (Kristin
        // 2026-12-17). The static first frame wins over the
        // full-size animated first sticker.
        assertThat(
            catalogCoverUrl(
                coverUrl = "null",
                socialImageUrl = "/api/stickers/packs/x/social-image",
                previewCoverUrl = "/api/stickers/packs/x/stickers/0",
            ),
        ).isEqualTo("/api/stickers/packs/x/social-image")
        assertThat(
            catalogCoverUrl(
                coverUrl = "",
                socialImageUrl = null,
                previewCoverUrl = "/api/stickers/packs/x/stickers/0",
            ),
        ).isEqualTo("/api/stickers/packs/x/stickers/0")
        assertThat(
            catalogCoverUrl(
                coverUrl = "/api/stickers/packs/x/cover",
                socialImageUrl = "/api/stickers/packs/x/social-image",
                previewCoverUrl = "/api/stickers/packs/x/stickers/0",
            ),
        ).isEqualTo("/api/stickers/packs/x/cover")
        assertThat(catalogCoverUrl(null, null, null)).isNull()
    }

    @Test
    fun `cover cache key is stable and version sensitive`() {
        val url = "https://getrelaysms.com/api/stickers/packs/x/cover?v=abc"
        assertThat(catalogCoverCacheKey(url)).isEqualTo(catalogCoverCacheKey(url))
        assertThat(catalogCoverCacheKey(url))
            .isNotEqualTo(catalogCoverCacheKey(url.replace("abc", "def")))
        assertThat(catalogCoverCacheKey(url)).hasLength(64)
    }

    @Test
    fun `cover is fresh for 24 hours then revalidates`() {
        assertThat(catalogCoverIsFresh(1_000L, 1_000L)).isTrue()
        assertThat(
            catalogCoverIsFresh(1_000L, 1_000L + CATALOG_CACHE_TTL_MS - 1),
        ).isTrue()
        assertThat(
            catalogCoverIsFresh(1_000L, 1_000L + CATALOG_CACHE_TTL_MS),
        ).isFalse()
        assertThat(catalogCoverIsFresh(0L, 1_000L)).isFalse()
        assertThat(catalogCoverIsFresh(2_000L, 1_000L)).isFalse()
    }

    @Test
    fun `304 refreshes the cached body and 200 replaces it`() {
        assertThat(catalogResponseAction(304))
            .isEqualTo(CatalogResponseAction.REFRESH_CACHED)
        assertThat(catalogResponseAction(200))
            .isEqualTo(CatalogResponseAction.REPLACE_CACHE)
    }

    @Test
    fun `failures serve the stale cache or fail`() {
        assertThat(catalogResponseAction(500))
            .isEqualTo(CatalogResponseAction.SERVE_STALE_OR_FAIL)
        assertThat(catalogResponseAction(404))
            .isEqualTo(CatalogResponseAction.SERVE_STALE_OR_FAIL)
        assertThat(catalogResponseAction(null))
            .isEqualTo(CatalogResponseAction.SERVE_STALE_OR_FAIL)
    }
}
