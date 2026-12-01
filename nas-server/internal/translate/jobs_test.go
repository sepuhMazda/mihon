package translate

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

func TestJobManagerLifecycleCacheSkipAndCancel(t *testing.T) {
	dir := t.TempDir()
	store, err := OpenStore(filepath.Join(dir, "translations.db"), "", nil)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer store.Close()

	// Pre-seed page 0 in permanent translation cache.
	if err := store.Put(context.Background(), PageTranslation{
		PageHash:   "hash-page-0",
		TargetLang: "id",
		SourceLang: "ja",
		Engine:     "cached",
		Blocks:     []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "A", Translated: "A-id"}},
	}); err != nil {
		t.Fatalf("seed cache: %v", err)
	}

	var llmCalls atomic.Int32
	mockRouter := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		llmCalls.Add(1)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"choices":[{"finish_reason":"stop","message":{"content":"{\"translations\":[{\"i\":0,\"t\":\"Terjemahan\"}]}"}}]}`))
	}))
	defer mockRouter.Close()

	svc := NewService(Config{
		BaseURL:   mockRouter.URL,
		APIKey:    "sk-test-job",
		TextModel: "test-model",
		Timeout:   10 * time.Second,
	}, store)

	mgr := NewJobManager(svc, store)
	defer mgr.Close()

	snap, err := mgr.Submit(context.Background(), SubmitJobRequest{
		SourceDir:   "Hitomi (JA)",
		MangaDir:    "Oyatsu no Jikan",
		ChapterDir:  "manga_Chapter",
		MangaTitle:  "Oyatsu no Jikan",
		ChapterName: "Chapter",
		MangaID:     101,
		ChapterID:   202,
		TargetLang:  "id",
		SourceLang:  "ja",
		Pages: []JobPageInput{
			{Index: 0, PageHash: "hash-page-0", Blocks: []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "A"}}},
			{Index: 1, PageHash: "hash-page-1", Blocks: []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "B"}}},
			{Index: 2, PageHash: "hash-page-2", Blocks: []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "C"}}},
		},
	})
	if err != nil {
		t.Fatalf("Submit: %v", err)
	}
	if snap.TotalPages != 3 || snap.CompletedPages != 1 {
		t.Fatalf("expected 1/3 initially done from cache, got %d/%d", snap.CompletedPages, snap.TotalPages)
	}

	// Wait for background worker to finish remaining 2 pages.
	deadline := time.Now().Add(5 * time.Second)
	var final JobSnapshot
	for time.Now().Before(deadline) {
		jobs, err := mgr.ListJobs(context.Background(), false)
		if err != nil {
			t.Fatalf("ListJobs: %v", err)
		}
		if len(jobs) == 1 && jobs[0].Status == JobStatusCompleted {
			final = jobs[0]
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if final.Status != JobStatusCompleted || final.CompletedPages != 3 || final.FailedPages != 0 {
		t.Fatalf("expected completed 3/3, got %+v", final)
	}
	if llmCalls.Load() != 2 {
		t.Fatalf("expected exactly 2 LLM calls (page 0 skipped from cache), got %d", llmCalls.Load())
	}

	// Verify manifest details updated to 3/3.
	manifest, err := svc.ChapterManifest(context.Background())
	if err != nil {
		t.Fatalf("ChapterManifest: %v", err)
	}
	detail := manifest.Details["id"]["Hitomi (JA)"]["Oyatsu no Jikan"]["manga_Chapter"]
	if detail.PagesDone != 3 || detail.TotalPages != 3 {
		t.Fatalf("expected manifest detail 3/3, got %+v", detail)
	}

	// Verify job_pages rows were cleaned up after completion.
	var remainingPages int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM translation_job_pages WHERE job_id = ?`, final.JobID).Scan(&remainingPages); err != nil {
		t.Fatalf("count remaining pages: %v", err)
	}
	if remainingPages != 0 {
		t.Fatalf("expected 0 remaining job_pages after completion, got %d", remainingPages)
	}
}

func TestJobManagerCancelAndRestartRecovery(t *testing.T) {
	dir := t.TempDir()
	store, err := OpenStore(filepath.Join(dir, "translations.db"), "", nil)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer store.Close()

	blockCh := make(chan struct{})
	var calls atomic.Int32
	mockRouter := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c := calls.Add(1)
		if c == 1 {
			select {
			case <-blockCh:
			case <-r.Context().Done():
				return
			}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"finish_reason": "stop", "message": map[string]string{"content": `{"translations":[{"i":0,"t":"OK"}]}`}},
			},
		})
	}))
	defer mockRouter.Close()

	svc := NewService(Config{
		BaseURL:   mockRouter.URL,
		APIKey:    "sk-test-cancel",
		TextModel: "test-model",
		Timeout:   10 * time.Second,
	}, store)

	mgr := NewJobManager(svc, store)
	snap, err := mgr.Submit(context.Background(), SubmitJobRequest{
		SourceDir:  "Hitomi (JA)",
		MangaDir:   "Cancel Manga",
		ChapterDir: "Ch1",
		TargetLang: "id",
		Pages: []JobPageInput{
			{Index: 0, PageHash: "cancel-h0", Blocks: []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "X"}}},
			{Index: 1, PageHash: "cancel-h1", Blocks: []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "Y"}}},
		},
	})
	if err != nil {
		t.Fatalf("Submit: %v", err)
	}

	// Wait briefly until first request is in-flight, then cancel.
	time.Sleep(80 * time.Millisecond)
	ok, err := mgr.CancelJob(context.Background(), snap.JobID)
	if err != nil || !ok {
		t.Fatalf("CancelJob: ok=%v err=%v", ok, err)
	}
	active, err := mgr.ListJobs(context.Background(), true)
	if err != nil || len(active) != 0 {
		t.Fatalf("expected 0 active jobs after cancel, got %+v (err=%v)", active, err)
	}
	mgr.Close()
	close(blockCh)

	// Simulate an interrupted 'running' job on restart -> new JobManager must auto-resume & finish it.
	now := time.Now().Unix()
	blob, _ := gzipBlocks([]Block{{Box: [4]float64{0, 0, 1, 1}, Original: "Recovered"}})
	_, _ = store.db.Exec(`
		INSERT INTO translation_jobs(job_id, source_dir, manga_dir, chapter_dir, manga_title, chapter_name, target_lang, source_lang, status, total_pages, completed_pages, failed_pages, last_error, created_at, updated_at)
		VALUES ('tr-recover', 'Hitomi (JA)', 'Recovered Manga', 'Ch1', 'Recovered Manga', 'Ch1', 'id', 'ja', 'running', 1, 0, 0, '', ?, ?)
	`, now, now)
	_, _ = store.db.Exec(`
		INSERT INTO translation_job_pages(job_id, page_index, page_hash, blocks_gzip, status, error)
		VALUES ('tr-recover', 0, 'rec-h0', ?, 'pending', '')
	`, blob)

	mgr2 := NewJobManager(svc, store)
	defer mgr2.Close()

	deadline := time.Now().Add(5 * time.Second)
	recovered := false
	for time.Now().Before(deadline) {
		jobs, _ := mgr2.ListJobs(context.Background(), false)
		for _, j := range jobs {
			if j.JobID == "tr-recover" && j.Status == JobStatusCompleted && j.CompletedPages == 1 {
				recovered = true
				break
			}
		}
		if recovered {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !recovered {
		t.Fatalf("expected tr-recover to auto-resume and complete on restart")
	}
}
