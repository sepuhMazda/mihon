package eu.kanade.tachiyomi.data.download.remote

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class RemoteTranslateModelsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `parses live Jetson v1_6_0 status with cooldowns`() {
        val raw = """
            {
              "enabled": true,
              "base_url": "http://100.104.112.122:20128/v1",
              "text_model": "ag/gemini-3.8-flash-low",
              "text_fallback_models": ["oc/deepseek-v4.1-flash-free", "oc/hy4-flash-free"],
              "vision_model": "",
              "timeout_sec": 90,
              "using_override": true,
              "cooldowns": [
                {
                  "model": "ag/gemini-3.8-flash-low",
                  "reason": "9router HTTP 503",
                  "retry_in_sec": 177
                }
              ],
              "cached_pages": 12
            }
        """.trimIndent()

        val parsed = json.decodeFromString<RemoteTranslateStatusResponse>(raw)
        parsed.enabled shouldBe true
        parsed.textModel shouldBe "ag/gemini-3.8-flash-low"
        parsed.textFallbackModels shouldBe listOf("oc/deepseek-v4.1-flash-free", "oc/hy4-flash-free")
        parsed.timeoutSec shouldBe 90
        parsed.usingOverride shouldBe true
        parsed.cachedPages shouldBe 12
        parsed.cooldowns.size shouldBe 1
        parsed.cooldowns[0].model shouldBe "ag/gemini-3.8-flash-low"
        parsed.cooldowns[0].retryInSec shouldBe 177
    }

    @Test
    fun `parses config, models, and failover test responses`() {
        val configRaw = """
            {
              "enabled": true,
              "base_url": "http://100.104.112.122:20128/v1",
              "api_key_configured": true,
              "api_key_masked": "sk-b...a2e4",
              "text_model": "oc/deepseek-v4.1-flash-free",
              "text_fallback_models": ["oc/hy4-flash-free"],
              "vision_model": "",
              "vision_fallback_models": [],
              "timeout_sec": 90,
              "using_override": true,
              "cooldowns": []
            }
        """.trimIndent()
        val cfg = json.decodeFromString<RemoteTranslateConfigResponse>(configRaw)
        cfg.apiKeyConfigured shouldBe true
        cfg.apiKeyMasked shouldBe "sk-b...a2e4"
        cfg.textModel shouldBe "oc/deepseek-v4.1-flash-free"
        cfg.textFallbackModels shouldBe listOf("oc/hy4-flash-free")

        val modelsRaw = """
            {
              "base_url": "http://100.104.112.122:20128/v1",
              "models": [
                {"id": "oc/deepseek-v4.1-flash-free", "owned_by": "opencode"},
                {"id": "oc/hy4-flash-free", "owned_by": "opencode"}
              ]
            }
        """.trimIndent()
        val models = json.decodeFromString<RemoteTranslateModelsResponse>(modelsRaw)
        models.models.size shouldBe 2
        models.models[0].id shouldBe "oc/deepseek-v4.1-flash-free"

        val testRaw = """
            {
              "ok": true,
              "model_used": "oc/deepseek-v4.1-flash-free",
              "fallback_used": true,
              "sample_original": "おはよう！元気？",
              "sample_translated": "Pagi! Apa kabar?",
              "latency_ms": 2313,
              "attempts": [
                {"model": "ag/gemini-3.8-flash-low", "ok": false, "error": "9router HTTP 503"},
                {"model": "oc/deepseek-v4.1-flash-free", "ok": true}
              ]
            }
        """.trimIndent()
        val testRes = json.decodeFromString<RemoteTranslateTestResponse>(testRaw)
        testRes.ok shouldBe true
        testRes.fallbackUsed shouldBe true
        testRes.modelUsed shouldBe "oc/deepseek-v4.1-flash-free"
        testRes.sampleTranslated shouldBe "Pagi! Apa kabar?"
        testRes.attempts.size shouldBe 2
    }

    @Test
    fun `encodes explicit empty fallback list for clearing fallbacks`() {
        val req = RemoteTranslateConfigUpdateRequest(textFallbackModels = emptyList())
        val encoded = json.encodeToString(RemoteTranslateConfigUpdateRequest.serializer(), req)
        encoded shouldContain "\"text_fallback_models\":[]"
    }

    @Test
    fun `parses live Jetson v1_6_1 manifest with per-chapter page counts`() {
        val raw = """
            {
              "languages": {
                "id": {
                  "Hitomi (JA)": {
                    "Karami Zakari Dousoukaihen": ["doujinshi_Chapter"]
                  }
                }
              },
              "details": {
                "id": {
                  "Hitomi (JA)": {
                    "Karami Zakari Dousoukaihen": {
                      "doujinshi_Chapter": {
                        "pages_done": 8,
                        "total_pages": 98,
                        "updated_at": 1796129845
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val manifest = json.decodeFromString<RemoteTranslatedChaptersManifest>(raw)
        val detail = manifest.details["id"]?.get("Hitomi (JA)")
            ?.get("Karami Zakari Dousoukaihen")
            ?.get("doujinshi_Chapter")
        detail?.pagesDone shouldBe 8
        detail?.totalPages shouldBe 98
    }

    @Test
    fun `parses and encodes Jetson v1_7_0 server translation jobs`() {
        val req = RemoteTranslateJobRequest(
            source = "Hitomi (JA)",
            manga = "Oyatsu no Jikan",
            chapter = "manga_Chapter",
            mangaTitle = "Oyatsu no Jikan",
            chapterName = "Chapter",
            mangaId = 10L,
            chapterId = 20L,
            targetLang = "id",
            sourceLang = "auto",
            pages = listOf(
                RemoteTranslateJobPage(
                    index = 0,
                    pageHash = "abc123",
                    alreadyCached = true,
                ),
            ),
        )
        val encoded = json.encodeToString(RemoteTranslateJobRequest.serializer(), req)
        encoded shouldContain "\"already_cached\":true"

        val jobsRaw = """
            {
              "jobs": [
                {
                  "job_id": "tr-1234abcd",
                  "source": "Hitomi (JA)",
                  "manga": "Oyatsu no Jikan",
                  "chapter": "manga_Chapter",
                  "manga_title": "Oyatsu no Jikan",
                  "chapter_name": "Chapter",
                  "manga_id": 10,
                  "chapter_id": 20,
                  "target_lang": "id",
                  "status": "running",
                  "total_pages": 224,
                  "completed_pages": 55,
                  "failed_pages": 0
                }
              ]
            }
        """.trimIndent()
        val jobsResp = json.decodeFromString<RemoteTranslateJobsResponse>(jobsRaw)
        jobsResp.jobs.size shouldBe 1
        jobsResp.jobs[0].jobId shouldBe "tr-1234abcd"
        jobsResp.jobs[0].status shouldBe "running"
        jobsResp.jobs[0].completedPages shouldBe 55
        jobsResp.jobs[0].totalPages shouldBe 224
    }
}
