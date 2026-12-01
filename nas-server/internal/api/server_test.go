package api

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"testing"
	"time"

	"mihon-nas-server/internal/cache"
	"mihon-nas-server/internal/fetcher"
	"mihon-nas-server/internal/index"
	"mihon-nas-server/internal/storage"
	"mihon-nas-server/internal/translate"
)

func makeTestCBZ(t *testing.T, files map[string][]byte) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, content := range files {
		fw, err := zw.Create(name)
		if err != nil {
			t.Fatalf("create zip entry %s: %v", name, err)
		}
		if _, err := fw.Write(content); err != nil {
			t.Fatalf("write zip entry %s: %v", name, err)
		}
	}
	if err := zw.Close(); err != nil {
		t.Fatalf("close zip: %v", err)
	}
	return buf.Bytes()
}

func newTestServer(t *testing.T) (*httptest.Server, string) {
	t.Helper()
	tmp := t.TempDir()
	store, err := storage.NewLocalStore(filepath.Join(tmp, "nas"))
	if err != nil {
		t.Fatalf("local store: %v", err)
	}
	idx, err := index.Open(filepath.Join(tmp, "index.db"))
	if err != nil {
		t.Fatalf("sqlite index: %v", err)
	}
	t.Cleanup(func() { _ = idx.Close() })

	rc, err := cache.NewChapterCache(filepath.Join(tmp, "cache"), 16*1024*1024)
	if err != nil {
		t.Fatalf("cache: %v", err)
	}
	fm, err := fetcher.NewManager(filepath.Join(tmp, "fetch"), 16*1024*1024, store, idx, rc)
	if err != nil {
		t.Fatalf("fetch manager: %v", err)
	}
	t.Cleanup(fm.Close)

	const token = "secret-test-token"
	srv, err := NewServer(token, 10*1024*1024, store, idx, rc, fm, nil)
	if err != nil {
		t.Fatalf("server: %v", err)
	}
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	return ts, token
}

func TestFullChapterLifecycle(t *testing.T) {
	ts, token := newTestServer(t)

	// 1. Unauthorized check
	resp, err := http.Get(ts.URL + "/api/v1/health")
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}

	// 2. Upload valid CBZ (with natural-sort test: 2.jpg vs 10.jpg + ComicInfo.xml)
	cbzBytes := makeTestCBZ(t, map[string][]byte{
		"ComicInfo.xml": []byte("<ComicInfo/>"),
		"10.jpg":        []byte("PAGE-TEN"),
		"2.jpg":         []byte("PAGE-TWO"),
		"1.png":         []byte("PAGE-ONE"),
	})
	q := url.Values{
		"source":  {"MangaDex (EN)"},
		"manga":   {"One Piece"},
		"chapter": {"Ch. 1000_a1b2c3"},
	}
	req, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/chapter?"+q.Encode(), bytes.NewReader(cbzBytes))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload expected 200, got %d", resp.StatusCode)
	}

	// 3. Manifest contains uploaded chapter
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/manifest", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var manifest index.Manifest
	if err := json.NewDecoder(resp.Body).Decode(&manifest); err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	chapters := manifest.Sources["MangaDex (EN)"]["One Piece"]
	if len(chapters) != 1 || chapters[0] != "Ch. 1000_a1b2c3" {
		t.Fatalf("unexpected manifest chapters: %#v", manifest.Sources)
	}

	// 4. List pages & verify natural order (1.png, 2.jpg, 10.jpg; ComicInfo.xml skipped)
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/chapter/pages?"+q.Encode(), nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var pagesResp struct {
		Pages []struct {
			Index int    `json:"index"`
			Name  string `json:"name"`
		} `json:"pages"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&pagesResp); err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if len(pagesResp.Pages) != 3 || pagesResp.Pages[0].Name != "1.png" || pagesResp.Pages[1].Name != "2.jpg" || pagesResp.Pages[2].Name != "10.jpg" {
		t.Fatalf("unexpected pages order: %#v", pagesResp.Pages)
	}

	// 5. Fetch page 2 (10.jpg)
	qPage := url.Values{
		"source":  {"MangaDex (EN)"},
		"manga":   {"One Piece"},
		"chapter": {"Ch. 1000_a1b2c3"},
		"index":   {"2"},
	}
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/chapter/page?"+qPage.Encode(), nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if string(body) != "PAGE-TEN" {
		t.Fatalf("expected PAGE-TEN, got %q", string(body))
	}

	// 6. Reject path traversal
	qBad := url.Values{"source": {"../etc"}, "manga": {"x"}, "chapter": {"y"}}
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/chapter?"+qBad.Encode(), bytes.NewReader(cbzBytes))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on traversal, got %d", resp.StatusCode)
	}

	// 7. Delete chapter & verify manifest is empty
	req, _ = http.NewRequest(http.MethodDelete, ts.URL+"/api/v1/chapter?"+q.Encode(), nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete expected 200, got %d", resp.StatusCode)
	}

	req, _ = http.NewRequest(http.MethodPost, ts.URL+"/api/v1/reindex", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var stats index.ReindexStats
	_ = json.NewDecoder(resp.Body).Decode(&stats)
	_ = resp.Body.Close()
	if stats.Total != 0 {
		t.Fatalf("expected 0 indexed chapters after delete, got %d", stats.Total)
	}
}

func TestOversizedChapterReadsDirectlyWithoutCaching(t *testing.T) {
	tmp := t.TempDir()
	store, err := storage.NewLocalStore(filepath.Join(tmp, "nas"))
	if err != nil {
		t.Fatal(err)
	}
	idx, err := index.Open(filepath.Join(tmp, "index.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer idx.Close()

	// Tiny cache limit (10 bytes) forces direct read path from storage.
	rc, err := cache.NewChapterCache(filepath.Join(tmp, "cache"), 10)
	if err != nil {
		t.Fatal(err)
	}
	const token = "tok"
	srv, err := NewServer(token, 10*1024*1024, store, idx, rc, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewServer(srv)
	defer ts.Close()

	// Invalid ZIP must be rejected with 400
	q := url.Values{"source": {"Src"}, "manga": {"M"}, "chapter": {"C1"}}
	req, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/chapter?"+q.Encode(), bytes.NewReader([]byte("not a zip")))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on invalid zip, got %d", resp.StatusCode)
	}

	// Valid CBZ larger than 10-byte cache limit
	cbzBytes := makeTestCBZ(t, map[string][]byte{"001.jpg": []byte("DIRECT-STREAM-DATA")})
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/chapter?"+q.Encode(), bytes.NewReader(cbzBytes))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("upload expected 200, got %d", resp.StatusCode)
	}

	qPage := url.Values{"source": {"Src"}, "manga": {"M"}, "chapter": {"C1"}, "index": {"0"}}
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/chapter/page?"+qPage.Encode(), nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if string(body) != "DIRECT-STREAM-DATA" {
		t.Fatalf("expected DIRECT-STREAM-DATA, got %q", string(body))
	}
	if used, _ := rc.Stats(); used != 0 {
		t.Fatalf("expected 0 bytes in RAM cache for oversized chapter, got %d", used)
	}
}

func TestServerSideFetchAndFallback(t *testing.T) {
	// Mock remote manga image host
	validJPEG := append([]byte{0xFF, 0xD8, 0xFF, 0xE0}, bytes.Repeat([]byte("A"), 32)...)
	validPNG := append([]byte{0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A}, bytes.Repeat([]byte("B"), 32)...)

	imgHost := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Test-Header") != "ok" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		switch r.URL.Path {
		case "/p1":
			w.Header().Set("Content-Type", "image/jpeg")
			_, _ = w.Write(validJPEG)
		case "/p2":
			w.Header().Set("Content-Type", "image/png")
			_, _ = w.Write(validPNG)
		case "/cloudflare-html":
			w.Header().Set("Content-Type", "text/html")
			_, _ = w.Write([]byte("<!DOCTYPE html><html><body>Just a moment...</body></html>"))
		default:
			w.WriteHeader(http.StatusForbidden)
		}
	}))
	defer imgHost.Close()

	ts, token := newTestServer(t)

	pollJob := func(jobID string) fetcher.JobSnapshot {
		deadline := time.Now().Add(5 * time.Second)
		for time.Now().Before(deadline) {
			req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/jobs/"+jobID, nil)
			req.Header.Set("Authorization", "Bearer "+token)
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			var snap fetcher.JobSnapshot
			_ = json.NewDecoder(resp.Body).Decode(&snap)
			_ = resp.Body.Close()
			if snap.Status != fetcher.StatusQueued && snap.Status != fetcher.StatusRunning {
				return snap
			}
			time.Sleep(25 * time.Millisecond)
		}
		t.Fatalf("timed out waiting for job %s", jobID)
		return fetcher.JobSnapshot{}
	}

	// 1. Successful server-side fetch
	payload, _ := json.Marshal(fetcher.FetchRequest{
		SourceDir:    "MangaDex (EN)",
		MangaDir:     "Jihon Test",
		ChapterDir:   "Ch 1_fetch",
		ComicInfoXML: "<ComicInfo/>",
		Pages: []fetcher.FetchPageRequest{
			{URL: imgHost.URL + "/p1", Headers: map[string]string{"X-Test-Header": "ok"}},
			{URL: imgHost.URL + "/p2", Headers: map[string]string{"X-Test-Header": "ok"}},
		},
	})
	req, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/jobs/fetch", bytes.NewReader(payload))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202, got %d", resp.StatusCode)
	}
	var submitted fetcher.JobSnapshot
	_ = json.NewDecoder(resp.Body).Decode(&submitted)
	_ = resp.Body.Close()

	done := pollJob(submitted.JobID)
	if done.Status != fetcher.StatusCompleted || done.CompletedPages != 2 {
		t.Fatalf("expected completed with 2 pages, got %#v", done)
	}

	// Verify page 1 is readable via streaming endpoint
	qPage := url.Values{"source": {"MangaDex (EN)"}, "manga": {"Jihon Test"}, "chapter": {"Ch 1_fetch"}, "index": {"1"}}
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/chapter/page?"+qPage.Encode(), nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	gotBytes, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if !bytes.Equal(gotBytes, validPNG) {
		t.Fatalf("fetched PNG mismatch")
	}

	// 2. Cloudflare HTML response triggers needs_fallback
	badPayload, _ := json.Marshal(fetcher.FetchRequest{
		SourceDir:  "MangaDex (EN)",
		MangaDir:   "Jihon Test",
		ChapterDir: "Ch 2_blocked",
		Pages: []fetcher.FetchPageRequest{
			{URL: imgHost.URL + "/cloudflare-html", Headers: map[string]string{"X-Test-Header": "ok"}},
		},
	})
	req, _ = http.NewRequest(http.MethodPost, ts.URL+"/api/v1/jobs/fetch", bytes.NewReader(badPayload))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var blockedSub fetcher.JobSnapshot
	_ = json.NewDecoder(resp.Body).Decode(&blockedSub)
	_ = resp.Body.Close()

	blockedDone := pollJob(blockedSub.JobID)
	if blockedDone.Status != fetcher.StatusNeedsFallback {
		t.Fatalf("expected needs_fallback on HTML response, got %#v", blockedDone)
	}
}

func TestLibrarySyncLifecycle(t *testing.T) {
	ts, token := newTestServer(t)

	// 1. Initially no snapshot exists
	req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/sync/library/meta", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var meta index.SyncMeta
	_ = json.NewDecoder(resp.Body).Decode(&meta)
	_ = resp.Body.Close()
	if meta.Exists {
		t.Fatalf("expected no snapshot initially, got %#v", meta)
	}

	// 2. Reject non-gzip payload
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/sync/library", bytes.NewReader([]byte("plain text")))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for non-gzip, got %d", resp.StatusCode)
	}

	// 3. Upload valid gzip payload
	fakeGzip := append([]byte{0x1F, 0x8B, 0x08, 0x00}, []byte("FAKE-TACHIBK-PAYLOAD")...)
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/sync/library", bytes.NewReader(fakeGzip))
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("X-Device-Name", "Galaxy Z Flip4")
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on sync put, got %d", resp.StatusCode)
	}
	_ = json.NewDecoder(resp.Body).Decode(&meta)
	_ = resp.Body.Close()
	if !meta.Exists || meta.Revision != 1 || meta.DeviceName != "Galaxy Z Flip4" {
		t.Fatalf("unexpected sync meta: %#v", meta)
	}

	// 4. Download snapshot & verify byte-for-byte match
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/sync/library", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	got, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if !bytes.Equal(got, fakeGzip) {
		t.Fatalf("downloaded snapshot mismatch")
	}
}

func TestTranslationCachingAndFallback(t *testing.T) {
	llmCalls := 0
	mock9Router := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer router-key" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		model := req["model"].(string)
		if model == "vision-refuse" {
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{
					{"finish_reason": "content_filter", "message": map[string]string{"content": "I cannot process this image."}},
				},
			})
			return
		}
		llmCalls++
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{
					"finish_reason": "stop",
					"message": map[string]string{
						"content": `{"translations":[{"i":0,"t":"Selamat pagi!"},{"i":1,"t":"Ayo berangkat!"}]}`,
					},
				},
			},
		})
	}))
	defer mock9Router.Close()

	tmp := t.TempDir()
	store, _ := storage.NewLocalStore(filepath.Join(tmp, "nas"))
	idx, _ := index.Open(filepath.Join(tmp, "index.db"))
	defer idx.Close()
	rc, _ := cache.NewChapterCache(filepath.Join(tmp, "cache"), 4<<20)
	tStore, err := translate.OpenStore(filepath.Join(tmp, "translations.db"), filepath.Join(tmp, "work"), store)
	if err != nil {
		t.Fatal(err)
	}
	defer tStore.Close()

	svc := translate.NewService(translate.Config{
		BaseURL:     mock9Router.URL,
		APIKey:      "router-key",
		TextModel:   "deepseek-chat",
		VisionModel: "vision-refuse",
	}, tStore)

	const token = "tok"
	srv, _ := NewServer(token, 10<<20, store, idx, rc, nil, svc)
	ts := httptest.NewServer(srv)
	defer ts.Close()

	// 1. Vision refusal returns 422 needs_ocr_fallback
	vBody, _ := json.Marshal(translate.TranslateVisionRequest{
		PageHash:    "deadbeef",
		TargetLang:  "id",
		ImageBase64: "AAAA",
	})
	req, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/translate/vision", bytes.NewReader(vBody))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnprocessableEntity {
		t.Fatalf("expected 422 on vision refusal, got %d", resp.StatusCode)
	}

	// 2. OCR+Text translates once via 9Router and caches permanently
	bBody, _ := json.Marshal(translate.TranslateBlocksRequest{
		PageHash:   "deadbeef",
		TargetLang: "id",
		SourceLang: "ja",
		Blocks: []translate.Block{
			{Box: [4]float64{0.1, 0.1, 0.4, 0.2}, Original: "おはよう！", BgColor: "#FFFFFF"},
			{Box: [4]float64{0.5, 0.5, 0.8, 0.6}, Original: "行こう！", BgColor: "#FFFFFF"},
		},
	})
	req, _ = http.NewRequest(http.MethodPost, ts.URL+"/api/v1/translate/blocks", bytes.NewReader(bBody))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var tr1 translate.PageTranslation
	_ = json.NewDecoder(resp.Body).Decode(&tr1)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || len(tr1.Blocks) != 2 || tr1.Blocks[0].Translated != "Selamat pagi!" {
		t.Fatalf("unexpected translation result: status=%d tr=%#v", resp.StatusCode, tr1)
	}

	// 3. Second call hits permanent SQLite cache -> llmCalls MUST stay 1!
	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/translate/page?hash=deadbeef&lang=id", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var tr2 translate.PageTranslation
	_ = json.NewDecoder(resp.Body).Decode(&tr2)
	_ = resp.Body.Close()
	if !tr2.Cached || tr2.Blocks[1].Translated != "Ayo berangkat!" || llmCalls != 1 {
		t.Fatalf("expected cached hit with llmCalls=1, got llmCalls=%d tr=%#v", llmCalls, tr2)
	}

	// 4. Manual edit persists via PUT /api/v1/translate/page
	editBody, _ := json.Marshal(translate.PageTranslation{
		PageHash:   "deadbeef",
		TargetLang: "id",
		SourceLang: "ja",
		Blocks: []translate.Block{
			{Box: [4]float64{0.1, 0.1, 0.4, 0.2}, Original: "おはよう！", Translated: "Pagi!", BgColor: "#FFFFFF"},
		},
	})
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/translate/page", bytes.NewReader(editBody))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var trEdit translate.PageTranslation
	_ = json.NewDecoder(resp.Body).Decode(&trEdit)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || trEdit.Engine != "manual_edit" || trEdit.Blocks[0].Translated != "Pagi!" {
		t.Fatalf("unexpected manual edit response: status=%d tr=%#v", resp.StatusCode, trEdit)
	}

	// 5. Mark chapter translated & read chapter manifest
	chBody, _ := json.Marshal(translate.ChapterRecord{
		SourceDir:  "Hitomi (EN)",
		MangaDir:   "Test Manga",
		ChapterDir: "Chapter 1",
		TargetLang: "id",
		PagesDone:  20,
		TotalPages: 20,
	})
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/translate/chapter", bytes.NewReader(chBody))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 marking chapter translated, got %d", resp.StatusCode)
	}

	req, _ = http.NewRequest(http.MethodGet, ts.URL+"/api/v1/translate/manifest", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var chManifest translate.TranslatedChaptersManifest
	_ = json.NewDecoder(resp.Body).Decode(&chManifest)
	_ = resp.Body.Close()
	gotCh := chManifest.Languages["id"]["Hitomi (EN)"]["Test Manga"]
	if len(gotCh) != 1 || gotCh[0] != "Chapter 1" {
		t.Fatalf("unexpected translated chapter manifest: %#v", chManifest)
	}
	gotDetail := chManifest.Details["id"]["Hitomi (EN)"]["Test Manga"]["Chapter 1"]
	if gotDetail.PagesDone != 20 || gotDetail.TotalPages != 20 {
		t.Fatalf("unexpected translated chapter detail: %#v", gotDetail)
	}
}

func TestTranslateRemoteConfigModelsAndTestEndpoint(t *testing.T) {
	mock9Router := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/models" {
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": []map[string]string{
					{"id": "ag/model-b", "owned_by": "9router"},
					{"id": "ag/model-a", "owned_by": "9router"},
				},
			})
			return
		}
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		if req["model"] == "ag/dead-model" {
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error":"model not found"}`))
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{
					"finish_reason": "stop",
					"message": map[string]string{
						"content": `{"translations":[{"i":0,"t":"Selamat pagi! Apa kabar?"}]}`,
					},
				},
			},
		})
	}))
	defer mock9Router.Close()

	tmp := t.TempDir()
	store, _ := storage.NewLocalStore(filepath.Join(tmp, "nas"))
	idx, _ := index.Open(filepath.Join(tmp, "index.db"))
	defer idx.Close()
	rc, _ := cache.NewChapterCache(filepath.Join(tmp, "cache"), 4<<20)
	tStore, err := translate.OpenStore(filepath.Join(tmp, "translations.db"), filepath.Join(tmp, "work"), store)
	if err != nil {
		t.Fatal(err)
	}
	defer tStore.Close()

	svc := translate.NewService(translate.Config{
		BaseURL:        mock9Router.URL,
		APIKey:         "sk-initial-key-9999",
		TextModel:      "ag/default",
		ConfigFilePath: filepath.Join(tmp, "translator_config.json"),
	}, tStore)

	const token = "tok"
	srv, _ := NewServer(token, 10<<20, store, idx, rc, nil, svc)
	ts := httptest.NewServer(srv)
	defer ts.Close()

	// 1. GET /api/v1/translate/models
	req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/translate/models", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var modelsResp translate.ModelsResponse
	_ = json.NewDecoder(resp.Body).Decode(&modelsResp)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || len(modelsResp.Models) != 2 || modelsResp.Models[0].ID != "ag/model-a" {
		t.Fatalf("unexpected /models response: status=%d resp=%+v", resp.StatusCode, modelsResp)
	}

	// 2. PUT /api/v1/translate/config with broken primary + working fallback
	putBody := `{"text_model":"ag/dead-model","text_fallback_models":["ag/model-a"],"timeout_sec":45}`
	req, _ = http.NewRequest(http.MethodPut, ts.URL+"/api/v1/translate/config", bytes.NewBufferString(putBody))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var cfgView translate.ConfigView
	_ = json.NewDecoder(resp.Body).Decode(&cfgView)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || !cfgView.UsingOverride || cfgView.TextModel != "ag/dead-model" || cfgView.APIKeyMasked != "sk-i...9999" {
		t.Fatalf("unexpected PUT /config response: status=%d view=%+v", resp.StatusCode, cfgView)
	}

	// 3. POST /api/v1/translate/test fails over to ag/model-a
	req, _ = http.NewRequest(http.MethodPost, ts.URL+"/api/v1/translate/test", bytes.NewBufferString(`{"target_lang":"id"}`))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var testRes translate.TestResponse
	_ = json.NewDecoder(resp.Body).Decode(&testRes)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || !testRes.OK || !testRes.FallbackUsed || testRes.ModelUsed != "ag/model-a" {
		t.Fatalf("unexpected POST /test response: status=%d res=%+v", resp.StatusCode, testRes)
	}

	// 4. DELETE /api/v1/translate/config resets back to env default
	req, _ = http.NewRequest(http.MethodDelete, ts.URL+"/api/v1/translate/config", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = json.NewDecoder(resp.Body).Decode(&cfgView)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || cfgView.UsingOverride || cfgView.TextModel != "ag/default" {
		t.Fatalf("unexpected DELETE /config response: status=%d view=%+v", resp.StatusCode, cfgView)
	}
}
