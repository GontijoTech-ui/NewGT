package com.gtstore.agent

import com.gtstore.CatalogItem
import com.gtstore.CatalogManager
import com.gtstore.CatalogMetadataHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormiguinhaHtmlSimulationTest {

    @Test
    fun `simula paginacao de categoria superpsx preservando query sort`() {
        val categoryUrl = "https://www.superpsx.com/category/ps4/?pc_archive_sort=view"
        val html = """
            <html>
              <body>
                <header id="header">
                  <h2 class="entry-title"><a href="https://www.superpsx.com/featured-banner/">Banner Menu</a></h2>
                </header>
                <main>
                  <div class="penci-wrapper-posts-content">
                    <article class="item">
                      <h2 class="entry-title"><a href="https://www.superpsx.com/g2013ps/">God of War 2013 PS4</a></h2>
                    </article>
                    <article class="item">
                      <h2 class="entry-title"><a href="https://www.superpsx.com/bloodborne-ps4-iso/">Bloodborne PS4</a></h2>
                    </article>
                    <article class="item">
                      <h2 class="entry-title"><a href="https://www.superpsx.com/rdr2ps18/">Red Dead Redemption 2 PS4</a></h2>
                    </article>
                    <article class="item">
                      <h2 class="entry-title"><a href="https://www.superpsx.com/category/ps4/updates/">Ignorar Categoria</a></h2>
                    </article>
                  </div>
                  <div class="penci-pagination">
                    <a class="next page-numbers" href="https://www.superpsx.com/category/ps4/page/2/">Próxima</a>
                  </div>
                </main>
                <aside id="sidebar">
                  <h2 class="entry-title"><a href="https://www.superpsx.com/sidebar-post/">Sidebar</a></h2>
                </aside>
              </body>
            </html>
        """.trimIndent()

        val (posts, nextUrl) = SuperPsxHtmlParser.parseCategoryPage(html, categoryUrl)

        assertEquals(3, posts.size)
        assertEquals("https://www.superpsx.com/g2013ps/", posts[0].postUrl)
        assertEquals("https://www.superpsx.com/bloodborne-ps4-iso/", posts[1].postUrl)
        assertEquals("https://www.superpsx.com/rdr2ps18/", posts[2].postUrl)
        assertEquals(
            "https://www.superpsx.com/category/ps4/page/2/?pc_archive_sort=view",
            nextUrl
        )
    }

    @Test
    fun `simula bug antigo em 39 de 40 posts - CTA spsx dentro de entry-header com entry-content populado`() {
        val postUrl = "https://www.superpsx.com/g2013ps/"
        val html = """
            <html>
              <head><title>God of War PS4 FPKG - SuperPSX</title></head>
              <body>
                <header id="header" class="penci-header-wrap">
                  <nav><a href="https://www.superpsx.com/category/ps4/">PS4</a></nav>
                </header>
                <main>
                  <article>
                    <header class="entry-header spsx-ph">
                      <h1>God of War</h1>
                      <div class="spsx-ph-act">
                        <a class="spsx-cta" href="https://superpsx.com/dll-g2013ps/">Download Links</a>
                      </div>
                    </header>
                    <div class="entry-content">
                      <p>Confira a <a href="https://www.superpsx.com/g2013ps/">página oficial</a> ou veja screenshots.</p>
                      <p>Leia também <a href="https://www.superpsx.com/bloodborne-ps4-iso/">Bloodborne PS4</a>.</p>
                      <a href="https://www.superpsx.com/tag/action/">Action</a>
                    </div>
                  </article>
                  <div class="penci-related-posts">
                    <a href="https://www.superpsx.com/dll-related-wrong/">Related Wrong</a>
                  </div>
                </main>
              </body>
            </html>
        """.trimIndent()

        val dllUrl = SuperPsxHtmlParser.extractDownloadPageUrl(html, postUrl)
        assertEquals("https://superpsx.com/dll-g2013ps/", dllUrl)
    }

    @Test
    fun `simula variacoes de slug e botoes js - dl, -dl, m3bft3, data-url e onclick`() {
        val dlPrefixHtml = """
            <article><div class="entry-content">
              <a class="spsx-btn" href="/dl-nhl24ps4/">Get Game</a>
            </div></article>
        """.trimIndent()
        assertEquals(
            "https://www.superpsx.com/dl-nhl24ps4/",
            SuperPsxHtmlParser.extractDownloadPageUrl(dlPrefixHtml, "https://www.superpsx.com/nhl-24/")
        )

        val dlSuffixHtml = """
            <article><div class="entry-content">
              <a href="https://www.superpsx.com/swjfo-dl/">Links</a>
            </div></article>
        """.trimIndent()
        assertEquals(
            "https://www.superpsx.com/swjfo-dl/",
            SuperPsxHtmlParser.extractDownloadPageUrl(dlSuffixHtml, "https://www.superpsx.com/star-wars/")
        )

        val genericSlugCtaHtml = """
            <article>
              <div class="entry-content">
                <a href="https://www.superpsx.com/how-to-install/">How to Install</a>
                <a class="button" href="https://www.superpsx.com/m3bft3/">Download PKG (12.4 GB)</a>
              </div>
            </article>
        """.trimIndent()
        assertEquals(
            "https://www.superpsx.com/m3bft3/",
            SuperPsxHtmlParser.extractDownloadPageUrl(genericSlugCtaHtml, "https://www.superpsx.com/mafia-3/")
        )

        val dataUrlHtml = """
            <article><div class="spsx-ph">
              <button data-url="/dll-bloodborne/">Baixar Agora</button>
            </div></article>
        """.trimIndent()
        assertEquals(
            "https://www.superpsx.com/dll-bloodborne/",
            SuperPsxHtmlParser.extractDownloadPageUrl(dataUrlHtml, "https://www.superpsx.com/bloodborne-ps4-iso/")
        )

        val onclickHtml = """
            <article><div class="entry-content">
              <span onclick="window.open('https://www.superpsx.com/dll-rdr2ps18/', '_blank')">Download Links</span>
            </div></article>
        """.trimIndent()
        assertEquals(
            "https://www.superpsx.com/dll-rdr2ps18/",
            SuperPsxHtmlParser.extractDownloadPageUrl(onclickHtml, "https://www.superpsx.com/rdr2ps18/")
        )

        val spsxHdrFallbackHtml = """
            <article>
              <div class="spsx-hdr">
                <a href="https://www.superpsx.com/dll-2020got/">Download</a>
              </div>
              <div class="entry-content"><p>Descrição sem links.</p></div>
            </article>
        """.trimIndent()
        assertEquals(
            "https://www.superpsx.com/dll-2020got/",
            SuperPsxHtmlParser.extractDownloadPageUrl(spsxHdrFallbackHtml, "https://www.superpsx.com/2020got/")
        )
    }

    @Test
    fun `simula fallback de WebView apos challenge JS e extracao multi-regiao completa`() {
        val postUrl = "https://www.superpsx.com/elden-ring-ps4-fpkg/"
        val challengeHtml = """
            <html><head><title>Just a moment...</title></head>
            <body><div id="cf-wrapper">Checking your browser before accessing superpsx.com</div></body></html>
        """.trimIndent()

        // HTTP inicial com challenge não encontra nada -> Crawler aciona fetchRenderedHtmlInWebView()
        assertNull(SuperPsxHtmlParser.extractDownloadPageUrl(challengeHtml, postUrl))
        assertTrue(SuperPsxHtmlParser.extractDirectPostHostEntries(challengeHtml, postUrl).isEmpty())

        // Após WebView resolver o challenge, o DOM real expõe o botão para /dll-eldenring/
        val renderedPostHtml = """
            <html><body><main><article>
              <header class="entry-header">
                <div class="spsx-ph-act">
                  <a class="spsx-cta" href="https://www.superpsx.com/dll-eldenring/">Download Links</a>
                </div>
              </header>
            </article></main></body></html>
        """.trimIndent()
        val dllUrl = SuperPsxHtmlParser.extractDownloadPageUrl(renderedPostHtml, postUrl)
        assertEquals("https://www.superpsx.com/dll-eldenring/", dllUrl)

        val dllHtml = """
            <html><body><main><article><div class="entry-content">
              <div class="spsx-ver">
                <div class="spsx-ver-t">Ver 1: CUSA28863 - EUR</div>
                <div class="spsx-file">
                  <div class="spsx-file-name">Game v1.00</div>
                  <div class="spsx-file-hosts">
                    <a href="https://mocha.my/eur1">Mocha</a>
                  </div>
                </div>
              </div>
              <div class="spsx-ver">
                <div class="spsx-ver-t">Ver 2: CUSA18723 - USA</div>
                <div class="spsx-file">
                  <div class="spsx-file-name">Game</div>
                  <div class="spsx-file-hosts">
                    <a href="https://vikingfile.com/f/usa1">VikingFile</a>
                    <a href="https://akirabox.com/ak/usa1">Akirabox</a>
                  </div>
                </div>
              </div>
              <div class="spsx-ver">
                <div class="spsx-ver-t">Ver 3: CUSA18723 - PT-BR (Brazil)</div>
                <div class="spsx-file">
                  <div class="spsx-file-name">Game</div>
                  <div class="spsx-file-hosts">
                    <a href="https://www.superpsx.com/go/filek?id=br1">FileK</a>
                    <a href="https://akirabox.com/ak/br1">Akirabox</a>
                  </div>
                </div>
                <div class="spsx-file">
                  <div class="spsx-file-name">Update v1.12</div>
                  <div class="spsx-file-note">Backport 5.05/6.72</div>
                  <div class="spsx-file-hosts">
                    <a href="https://www.superpsx.com/go/filek?id=br_upd">Filekeeper</a>
                  </div>
                </div>
                <div class="spsx-file">
                  <div class="spsx-file-name">DLC Shadow of the Erdtree</div>
                  <div class="spsx-file-hosts">
                    <a href="https://vikingfile.com/f/br_dlc">VikingFile</a>
                  </div>
                </div>
              </div>
            </div></article></main></body></html>
        """.trimIndent()

        val versions = SuperPsxHtmlParser.pickAllVersionsWithSupportedHosters(dllHtml, dllUrl!!)
        assertEquals(3, versions.size)
        // Ordem por região: PT-BR (0) -> USA (1) -> EUR (2)
        assertEquals(RegionRank.PT_BR, versions[0].regionRank)
        assertEquals("CUSA18723", versions[0].cusa)
        assertEquals("PT-BR", versions[0].regionTag)
        assertEquals(RegionRank.USA, versions[1].regionRank)
        assertEquals(RegionRank.EUR, versions[2].regionRank)

        val ptBrFiles = versions[0].files
        assertEquals(3, ptBrFiles.size)
        assertEquals(FileKind.GAME, ptBrFiles[0].kind)
        assertEquals(FileKind.UPDATE, ptBrFiles[1].kind)
        assertEquals(FileKind.DLC, ptBrFiles[2].kind)
        assertEquals("Filekeeper", ptBrFiles[0].preferredHosters().first().hostName)
        assertEquals("Akirabox", ptBrFiles[0].preferredHosters()[1].hostName)
    }

    @Test
    fun `simula PS4 Jailbreak Firmwares do log - detecta VikingFile direto e barra PS4UPDATE PUP antes do RemotePkgReader`() {
        val postUrl = "https://www.superpsx.com/ps4-jailbreak-firmwares/"
        val postHtml = """
            <article><div class="entry-content">
              <p>Firmware recovery:</p>
              <a href="https://vikingfile.com/f/fw1100pup">11.00 Recovery</a>
            </div></article>
        """.trimIndent()

        assertNull(SuperPsxHtmlParser.extractDownloadPageUrl(postHtml, postUrl))
        val directEntries = SuperPsxHtmlParser.extractDirectPostHostEntries(postHtml, postUrl)
        assertEquals(1, directEntries.size)
        assertEquals("https://vikingfile.com/f/fw1100pup", directEntries[0].vikingUrl)

        // Simula exatamente a URL pré-assinada do VikingFile/R2 vista no log (Magic 0x534C4232 = SLB2)
        val r2PresignedPupUrl =
            "https://cdn.vikingfile.com/blobs/9f8e7d6c5b4a?X-Amz-Algorithm=AWS4-HMAC-SHA256&response-content-disposition=attachment%3B%20filename%3D%22PS4UPDATE.PUP%22"
        assertTrue(SuperPsxHtmlParser.isNonPkgDownload(r2PresignedPupUrl))
        assertTrue(SuperPsxHtmlParser.isNonPkgDownload("https://example.com/PS4UPDATE.PUP"))
        assertTrue(
            SuperPsxHtmlParser.isNonPkgDownload(
                "https://cdn.example.com/blob",
                contentDisposition = "attachment; filename=\"PS4UPDATE.PUP\""
            )
        )

        // URLs .pkg válidas NÃO podem ser bloqueadas
        val validPkgPresignedUrl =
            "https://cdn.vikingfile.com/blobs/11223344?response-content-disposition=attachment%3B%20filename%3D%22UP0001-CUSA12345_00-GAME.pkg%22"
        assertFalse(SuperPsxHtmlParser.isNonPkgDownload(validPkgPresignedUrl))
        assertTrue(SuperPsxHtmlParser.looksLikePkgUrl("https://cdn.example.com/game.pkg?token=1"))
    }

    @Test
    fun `simula post realmente sem fonte suportada gerando diagnostico completo`() {
        val postUrl = "https://www.superpsx.com/game-changing-ps-pkg-store/"
        val postHtml = """
            <html>
              <head><title>Game Changing PS PKG Store - SuperPSX</title></head>
              <body>
                <article>
                  <div class="entry-content">
                    <p>Confira detalhes no <a href="https://github.com/example/store">GitHub</a>.</p>
                    <a href="https://keeplinks.org/p/abc123">Keeplinks</a>
                  </div>
                </article>
              </body>
            </html>
        """.trimIndent()

        assertNull(SuperPsxHtmlParser.extractDownloadPageUrl(postHtml, postUrl))
        assertTrue(SuperPsxHtmlParser.extractDirectPostHostEntries(postHtml, postUrl).isEmpty())

        val diag = SuperPsxHtmlParser.summarizePostLinksForDiag(postHtml, postUrl)
        assertTrue(diag.contains("html=${postHtml.length}"))
        assertTrue(diag.contains("title='Game Changing PS PKG Store - SuperPSX'"))
        assertTrue(diag.contains("https://github.com/example/store"))
    }

    @Test
    fun `simula variantes Bloodborne do log - separa 720p60fps, 1080p60fps, 720p, 1080p e update padrao`() {
        val eurPrelude = "[SuperPSX.com]-Bloodborne.GOTY-CUSA03173-EUR-Update-v1.09-PRELUDE.pkg"
        val eur720 = "[SuperPSX.com]-Bloodborne.GOTY-CUSA03173-EUR-v1.09-[720p60fps].pkg"
        val eur1080 = "[SuperPSX.com]-Bloodborne.GOTY-CUSA03173-EUR-v1.09-[1080p60fps].pkg"
        val usa720 = "[SPSX]-Bloodborne.C.E-CUSA00900-USA-v1.09-[60Fps-720p]-[DebugMenu]-PS4.pkg"
        val usa1080 = "[SPSX]-Bloodborne.C.E-CUSA00900-USA-v1.09-[60Fps-1080p]-[DebugMenu]-PS4.pkg"
        val usa30Fix = "[SPSX]-Bloodborne.C.E-CUSA00900-USA-v1.09-30fps-Frame-Pacing-Fix-PS4.pkg"

        val sigPrelude = CatalogMetadataHelper.variantSignature(eurPrelude)
        val sigEur720 = CatalogMetadataHelper.variantSignature(eur720)
        val sigEur1080 = CatalogMetadataHelper.variantSignature(eur1080)
        val sigUsa720 = CatalogMetadataHelper.variantSignature(usa720)
        val sigUsa1080 = CatalogMetadataHelper.variantSignature(usa1080)
        val sigUsa30Fix = CatalogMetadataHelper.variantSignature(usa30Fix)

        assertEquals("", sigPrelude)
        assertEquals("60fps|720p", sigEur720)
        assertEquals("60fps|1080p", sigEur1080)
        assertEquals("60fps|720p", sigUsa720)
        assertEquals("60fps|1080p", sigUsa1080)
        assertEquals("30fps|frame_pacing", sigUsa30Fix)

        // Nenhum deles pode sobrescrever o outro no CatalogManager
        assertTrue(CatalogMetadataHelper.areVariantsConflicting(sigPrelude, sigEur720))
        assertTrue(CatalogMetadataHelper.areVariantsConflicting(sigPrelude, sigEur1080))
        assertTrue(CatalogMetadataHelper.areVariantsConflicting(sigEur720, sigEur1080))
        assertTrue(CatalogMetadataHelper.areVariantsConflicting(sigUsa720, sigUsa1080))
        assertTrue(CatalogMetadataHelper.areVariantsConflicting(sigUsa720, sigUsa30Fix))

        // Mesma variante NÃO conflita (permite atualizar o próprio registro)
        assertFalse(CatalogMetadataHelper.areVariantsConflicting(sigEur720, sigEur720))
        assertFalse(CatalogMetadataHelper.areVariantsConflicting(sigPrelude, sigPrelude))

        // Tags de exibição geradas para novos registros
        assertEquals("[60fps] [720p]", CatalogMetadataHelper.buildVariantDisplayTags(eur720))
        assertEquals("[60fps] [1080p]", CatalogMetadataHelper.buildVariantDisplayTags(eur1080))
        assertEquals("[30fps Fix]", CatalogMetadataHelper.buildVariantDisplayTags(usa30Fix))

        // Casos simétricos invertidos e sem falsos positivos
        assertEquals("60fps|720p", CatalogMetadataHelper.variantSignature("Bloodborne-[60fps720p].pkg"))
        assertEquals("60fps|1080p", CatalogMetadataHelper.variantSignature("Bloodborne-[60fps1080p].pkg"))
        assertEquals("60fps|720p", CatalogMetadataHelper.variantSignature("Bloodborne-[720p+60fps].pkg"))
        assertEquals("900p", CatalogMetadataHelper.variantSignature("Game-900p-Patch.pkg"))
        assertEquals("1440p", CatalogMetadataHelper.variantSignature("Game-1440p.pkg"))
        assertEquals("", CatalogMetadataHelper.variantSignature("Cyberpunk.2077-CUSA16579-v1.61.pkg"))
        assertEquals("", CatalogMetadataHelper.variantSignature("WRC.10-c720p-Update_v1.09.pkg"))
    }

    @Test
    fun `valida CatalogManager findMatchingItemForSave com estado real do log sem sobrescritas`() {
        val eurContentId = "EP9000-CUSA03173_00-BLOODBORNE0000EU"
        val eurPrelude = "[SuperPSX.com]-Bloodborne.GOTY-CUSA03173-EUR-Update-v1.09-PRELUDE.pkg"
        val eur720 = "[SuperPSX.com]-Bloodborne.GOTY-CUSA03173-EUR-v1.09-[720p60fps].pkg"
        val eur1080 = "[SuperPSX.com]-Bloodborne.GOTY-CUSA03173-EUR-v1.09-[1080p60fps].pkg"

        // Cenário 1: Estado atual pós-log (índice 000016 ficou com [1080p60fps])
        val currentCatWith1080 = listOf(
            CatalogItem(
                catalogIndex = 16,
                title = "Bloodborne™ [UPDATE v01.09]",
                contentId = eurContentId,
                category = "gp",
                type = "UPDATE",
                version = "01.09",
                size = 181338112L,
                digest = "",
                digestMatches = true,
                url = "https://example.com/1080",
                fileName = eur1080
            )
        )

        // [1080p60fps] reencontra o índice 000016 para atualizar sem duplicar
        val (_, match1080) = CatalogManager.findMatchingItemForSave(
            items = currentCatWith1080,
            contentId = eurContentId,
            category = "gp",
            version = "01.09",
            fileName = eur1080,
            versionLabel = "CUSA03173 – EUR"
        )
        assertEquals(16, match1080?.catalogIndex)

        // PRELUDE (padrão) e [720p60fps] NÃO podem sobrescrever o 000016 (devem retornar null -> novo índice)
        val (_, matchPreludeOn1080) = CatalogManager.findMatchingItemForSave(
            items = currentCatWith1080,
            contentId = eurContentId,
            category = "gp",
            version = "01.09",
            fileName = eurPrelude,
            versionLabel = "CUSA03173 – EUR"
        )
        val (_, match720On1080) = CatalogManager.findMatchingItemForSave(
            items = currentCatWith1080,
            contentId = eurContentId,
            category = "gp",
            version = "01.09",
            fileName = eur720,
            versionLabel = "CUSA03173 – EUR"
        )
        assertNull(matchPreludeOn1080)
        assertNull(match720On1080)

        // Cenário 2: Bloodborne USA com 000010 ([60Fps-1080p]) e 000011 ([30fps Fix]) já cadastrados
        val usaContentId = "UP9000-CUSA00900_00-BLOODBORNE000000"
        val usa720 = "[SPSX]-Bloodborne.C.E-CUSA00900-USA-v1.09-[60Fps-720p]-[DebugMenu]-PS4.pkg"
        val usa1080 = "[SPSX]-Bloodborne.C.E-CUSA00900-USA-v1.09-[60Fps-1080p]-[DebugMenu]-PS4.pkg"
        val usa30Fix = "[SPSX]-Bloodborne.C.E-CUSA00900-USA-v1.09-30fps-Frame-Pacing-Fix-PS4.pkg"
        val usaCatalog = listOf(
            CatalogItem(
                catalogIndex = 10,
                title = "Bloodborne™ [UPDATE v01.09] [60fps]",
                contentId = usaContentId,
                category = "gp",
                type = "UPDATE",
                version = "01.09",
                size = 8690139136L,
                digest = "",
                digestMatches = true,
                url = "https://example.com/usa1080",
                fileName = usa1080
            ),
            CatalogItem(
                catalogIndex = 11,
                title = "Bloodborne™ [UPDATE v01.09] [30fps Fix]",
                contentId = usaContentId,
                category = "gp",
                type = "UPDATE",
                version = "01.09",
                size = 8690139136L,
                digest = "",
                digestMatches = true,
                url = "https://example.com/usa30",
                fileName = usa30Fix
            )
        )

        // 720p abre novo registro em vez de sobrescrever o 000010 (1080p)
        val (_, matchUsa720) = CatalogManager.findMatchingItemForSave(
            items = usaCatalog,
            contentId = usaContentId,
            category = "gp",
            version = "01.09",
            fileName = usa720,
            versionLabel = "CUSA00900 – USA"
        )
        val (_, matchUsa1080) = CatalogManager.findMatchingItemForSave(
            items = usaCatalog,
            contentId = usaContentId,
            category = "gp",
            version = "01.09",
            fileName = usa1080,
            versionLabel = "CUSA00900 – USA"
        )
        val (_, matchUsa30) = CatalogManager.findMatchingItemForSave(
            items = usaCatalog,
            contentId = usaContentId,
            category = "gp",
            version = "01.09",
            fileName = usa30Fix,
            versionLabel = "CUSA00900 – USA"
        )
        assertNull(matchUsa720)
        assertEquals(10, matchUsa1080?.catalogIndex)
        assertEquals(11, matchUsa30?.catalogIndex)
    }
}
