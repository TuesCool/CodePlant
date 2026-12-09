package com.codeplant.portal.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleExtractorEngineTest {

    @Test
    fun parseHtmlToArticle_extractsOutlineTextImagesAndLinks() {
        val html = """
            <html>
              <head>
                <title>Fallback Title</title>
                <meta property="og:title" content="深入浅出 PCB 与个人工具链" />
                <meta name="author" content="CodePlant Lab" />
              </head>
              <body>
                <nav><a href="/ignore-nav">Nav</a></nav>
                <article>
                  <h1>一、核心架构</h1>
                  <p>这里包含 <a href="/docs/guide.html">完整指南</a> 以及图文说明。</p>
                  <img data-src="/assets/diagram1.png" alt="架构图" />
                  <h2>二、实操流程</h2>
                  <ul><li>步骤 A</li><li>步骤 B</li></ul>
                  <img src="https://cdn.example.com/photo.jpg" alt="实操照片" />
                  <img src="data:image/svg+xml;base64,PHN2Zz4=" alt="spacer" />
                  <a href="javascript:void(0)">Ignore JS</a>
                  <a href="https://github.com/TuesCool/CodePlant">CodePlant 仓库</a>
                </article>
              </body>
            </html>
        """.trimIndent()

        val res = ArticleExtractorEngine.parseHtmlToArticle(html, "https://example.com/posts/101.html")
        assertEquals("深入浅出 PCB 与个人工具链", res.title)
        assertEquals("CodePlant Lab", res.author)
        assertEquals(2, res.outline.size)
        assertEquals(2, res.images.size)
        assertEquals("https://example.com/assets/diagram1.png", res.images[0].url)
        assertEquals("https://cdn.example.com/photo.jpg", res.images[1].url)
        assertEquals(2, res.links.size)
        assertEquals("https://example.com/docs/guide.html", res.links[0].url)
        assertEquals("https://github.com/TuesCool/CodePlant", res.links[1].url)
        assertTrue(res.markdownText.contains("![架构图](https://example.com/assets/diagram1.png)"))
        assertTrue(res.markdownText.contains("[完整指南](https://example.com/docs/guide.html)"))
    }
}
