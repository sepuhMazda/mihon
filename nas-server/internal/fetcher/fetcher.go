package fetcher

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"mihon-nas-server/internal/cache"
	"mihon-nas-server/internal/index"
	"mihon-nas-server/internal/storage"
)

const (
	StatusQueued        = "queued"
	StatusRunning       = "running"
	StatusCompleted     = "completed"
	StatusNeedsFallback = "needs_fallback"
	StatusFailed        = "failed"
)

var errNeedsFallback = errors.New("server fetch blocked; device fallback required")

type FetchPageRequest struct {
	URL     string            `json:"url"`
	Headers map[string]string `json:"headers,omitempty"`
}

type FetchRequest struct {
	SourceDir    string             `json:"source"`
	MangaDir     string             `json:"manga"`
	ChapterDir   string             `json:"chapter"`
	ComicInfoXML string             `json:"comic_info_xml,omitempty"`
	Pages        []FetchPageRequest `json:"pages"`
}

type JobSnapshot struct {
	JobID          string `json:"job_id"`
	SourceDir      string `json:"source"`
	MangaDir       string `json:"manga"`
	ChapterDir     string `json:"chapter"`
	Status         string `json:"status"`
	TotalPages     int    `json:"total_pages"`
	CompletedPages int    `json:"completed_pages"`
	SizeBytes      int64  `json:"size_bytes,omitempty"`
	Error          string `json:"error,omitempty"`
	UpdatedAt      int64  `json:"updated_at"`
}

type jobRecord struct {
	snap JobSnapshot
	req  FetchRequest
}

type Manager struct {
	workDir        string
	maxJobBytes    int64
	store          storage.Store
	idx            *index.SQLiteIndex
	readCache      *cache.ChapterCache
	httpClient     *http.Client
	queue          chan string
	stopCtx        context.Context
	stopCancel     context.CancelFunc

	mu         sync.Mutex
	jobs       map[string]*jobRecord
	activeKeys map[string]string // "source\x00manga\x00chapter" -> jobID
}

func NewManager(
	workDir string,
	maxJobBytes int64,
	store storage.Store,
	idx *index.SQLiteIndex,
	readCache *cache.ChapterCache,
) (*Manager, error) {
	if err := os.MkdirAll(workDir, 0o755); err != nil {
		return nil, fmt.Errorf("create fetch work dir: %w", err)
	}
	if maxJobBytes <= 0 {
		maxJobBytes = 96 * 1024 * 1024
	}
	ctx, cancel := context.WithCancel(context.Background())
	m := &Manager{
		workDir:     workDir,
		maxJobBytes: maxJobBytes,
		store:       store,
		idx:         idx,
		readCache:   readCache,
		httpClient: &http.Client{
			Timeout: 30 * time.Second,
		},
		queue:      make(chan string, 128),
		stopCtx:    ctx,
		stopCancel: cancel,
		jobs:       make(map[string]*jobRecord),
		activeKeys: make(map[string]string),
	}

	// Two background workers balance throughput against Jetson Nano 2 GB RAM.
	for i := 0; i < 2; i++ {
		go m.worker()
	}
	return m, nil
}

func (m *Manager) Close() {
	m.stopCancel()
}

func (m *Manager) Submit(req FetchRequest) (JobSnapshot, error) {
	if err := storage.ValidateSegment(req.SourceDir); err != nil {
		return JobSnapshot{}, fmt.Errorf("invalid source: %w", err)
	}
	if err := storage.ValidateSegment(req.MangaDir); err != nil {
		return JobSnapshot{}, fmt.Errorf("invalid manga: %w", err)
	}
	req.ChapterDir = storage.NormalizeChapterBase(req.ChapterDir)
	if err := storage.ValidateSegment(req.ChapterDir); err != nil {
		return JobSnapshot{}, fmt.Errorf("invalid chapter: %w", err)
	}
	if len(req.Pages) == 0 {
		return JobSnapshot{}, fmt.Errorf("pages list must not be empty")
	}

	key := req.SourceDir + "\x00" + req.MangaDir + "\x00" + req.ChapterDir

	m.mu.Lock()
	defer m.mu.Unlock()

	if existingID, ok := m.activeKeys[key]; ok {
		if rec, exists := m.jobs[existingID]; exists {
			return rec.snap, nil
		}
	}

	m.pruneLocked()
	jobID := newJobID()
	snap := JobSnapshot{
		JobID:      jobID,
		SourceDir:  req.SourceDir,
		MangaDir:   req.MangaDir,
		ChapterDir: req.ChapterDir,
		Status:     StatusQueued,
		TotalPages: len(req.Pages),
		UpdatedAt:  time.Now().Unix(),
	}
	m.jobs[jobID] = &jobRecord{snap: snap, req: req}
	m.activeKeys[key] = jobID

	select {
	case m.queue <- jobID:
	default:
		delete(m.jobs, jobID)
		delete(m.activeKeys, key)
		return JobSnapshot{}, fmt.Errorf("fetch queue is full")
	}
	return snap, nil
}

func (m *Manager) Get(jobID string) (JobSnapshot, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	rec, ok := m.jobs[jobID]
	if !ok {
		return JobSnapshot{}, false
	}
	return rec.snap, true
}

func (m *Manager) List() []JobSnapshot {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := make([]JobSnapshot, 0, len(m.jobs))
	for _, rec := range m.jobs {
		out = append(out, rec.snap)
	}
	return out
}

func (m *Manager) worker() {
	for {
		select {
		case <-m.stopCtx.Done():
			return
		case jobID := <-m.queue:
			m.runJob(jobID)
		}
	}
}

func (m *Manager) runJob(jobID string) {
	m.mu.Lock()
	rec, ok := m.jobs[jobID]
	if !ok {
		m.mu.Unlock()
		return
	}
	req := rec.req
	rec.snap.Status = StatusRunning
	rec.snap.UpdatedAt = time.Now().Unix()
	m.mu.Unlock()

	key := req.SourceDir + "\x00" + req.MangaDir + "\x00" + req.ChapterDir
	defer func() {
		m.mu.Lock()
		if m.activeKeys[key] == jobID {
			delete(m.activeKeys, key)
		}
		m.mu.Unlock()
	}()

	sizeBytes, err := m.executeFetch(jobID, req)
	m.mu.Lock()
	defer m.mu.Unlock()
	rec, ok = m.jobs[jobID]
	if !ok {
		return
	}
	rec.snap.UpdatedAt = time.Now().Unix()
	if err != nil {
		rec.snap.Error = err.Error()
		if errors.Is(err, errNeedsFallback) {
			rec.snap.Status = StatusNeedsFallback
		} else {
			rec.snap.Status = StatusFailed
		}
		log.Printf("fetch job %s (%s/%s/%s) ended with %s: %v", jobID, req.SourceDir, req.MangaDir, req.ChapterDir, rec.snap.Status, err)
		return
	}
	rec.snap.Status = StatusCompleted
	rec.snap.SizeBytes = sizeBytes
	rec.snap.CompletedPages = len(req.Pages)
	log.Printf("fetch job %s (%s/%s/%s) completed (%d bytes, %d pages)", jobID, req.SourceDir, req.MangaDir, req.ChapterDir, sizeBytes, len(req.Pages))
}

func (m *Manager) executeFetch(jobID string, req FetchRequest) (int64, error) {
	if err := os.MkdirAll(m.workDir, 0o755); err != nil {
		return 0, fmt.Errorf("work dir: %w", err)
	}
	tmpCBZPath := filepath.Join(m.workDir, jobID+".cbz")
	defer func() { _ = os.Remove(tmpCBZPath) }()

	tmpFile, err := os.OpenFile(tmpCBZPath, os.O_CREATE|os.O_RDWR|os.O_TRUNC, 0o640)
	if err != nil {
		return 0, fmt.Errorf("create temp cbz: %w", err)
	}
	zw := zip.NewWriter(tmpFile)

	digitCount := len(fmt.Sprintf("%d", len(req.Pages)))
	if digitCount < 3 {
		digitCount = 3
	}

	var totalBytes int64
	type pageResult struct {
		index int
		ext   string
		data  []byte
		err   error
	}

	// Process pages in bounded batches of 3 so peak RAM per job stays small (~5-15 MB).
	const batchSize = 3
	for start := 0; start < len(req.Pages); start += batchSize {
		end := start + batchSize
		if end > len(req.Pages) {
			end = len(req.Pages)
		}
		batchLen := end - start
		results := make([]pageResult, batchLen)
		var wg sync.WaitGroup

		for offset := 0; offset < batchLen; offset++ {
			idx := start + offset
			p := req.Pages[idx]
			wg.Add(1)
			go func(pos, pageIdx int, pageReq FetchPageRequest) {
				defer wg.Done()
				data, ext, fetchErr := m.fetchSinglePage(m.stopCtx, pageReq)
				results[pos] = pageResult{index: pageIdx, ext: ext, data: data, err: fetchErr}
			}(offset, idx, p)
		}
		wg.Wait()

		for _, res := range results {
			if res.err != nil {
				_ = zw.Close()
				_ = tmpFile.Close()
				return 0, fmt.Errorf("page %d: %w", res.index, res.err)
			}
			totalBytes += int64(len(res.data))
			if totalBytes > m.maxJobBytes {
				_ = zw.Close()
				_ = tmpFile.Close()
				return 0, fmt.Errorf("%w: chapter exceeds Jetson RAM fetch budget (%d MB)", errNeedsFallback, m.maxJobBytes/(1024*1024))
			}

			name := fmt.Sprintf("%0*d.%s", digitCount, res.index+1, res.ext)
			// Images are already compressed; Store avoids wasting CPU on Jetson Nano.
			hdr := &zip.FileHeader{
				Name:   name,
				Method: zip.Store,
			}
			fw, err := zw.CreateHeader(hdr)
			if err != nil {
				_ = zw.Close()
				_ = tmpFile.Close()
				return 0, err
			}
			if _, err := fw.Write(res.data); err != nil {
				_ = zw.Close()
				_ = tmpFile.Close()
				return 0, err
			}
			m.incrementCompleted(jobID)
		}
	}

	if strings.TrimSpace(req.ComicInfoXML) != "" {
		fw, err := zw.Create("ComicInfo.xml")
		if err != nil {
			_ = zw.Close()
			_ = tmpFile.Close()
			return 0, err
		}
		if _, err := io.WriteString(fw, req.ComicInfoXML); err != nil {
			_ = zw.Close()
			_ = tmpFile.Close()
			return 0, err
		}
	}

	if err := zw.Close(); err != nil {
		_ = tmpFile.Close()
		return 0, fmt.Errorf("finalize cbz: %w", err)
	}
	if _, err := tmpFile.Seek(0, io.SeekStart); err != nil {
		_ = tmpFile.Close()
		return 0, err
	}

	written, pageCount, err := m.store.PutChapterStream(
		m.stopCtx,
		req.SourceDir,
		req.MangaDir,
		req.ChapterDir,
		tmpFile,
		m.maxJobBytes+8*1024*1024,
	)
	_ = tmpFile.Close()
	if err != nil {
		return 0, fmt.Errorf("store chapter to NAS: %w", err)
	}

	m.readCache.Invalidate(cache.KeyFor(req.SourceDir, req.MangaDir, req.ChapterDir))
	if err := m.idx.UpsertChapter(m.stopCtx, req.SourceDir, req.MangaDir, req.ChapterDir, written, pageCount); err != nil {
		return 0, fmt.Errorf("update index: %w", err)
	}
	return written, nil
}

func (m *Manager) fetchSinglePage(ctx context.Context, pageReq FetchPageRequest) ([]byte, string, error) {
	const maxSinglePageBytes = 32 * 1024 * 1024
	var lastErr error

	for attempt := 0; attempt < 3; attempt++ {
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return nil, "", ctx.Err()
			case <-time.After(time.Duration(attempt) * time.Second):
			}
		}

		req, err := http.NewRequestWithContext(ctx, http.MethodGet, pageReq.URL, nil)
		if err != nil {
			return nil, "", fmt.Errorf("%w: invalid url: %v", errNeedsFallback, err)
		}
		for k, v := range pageReq.Headers {
			req.Header.Set(k, v)
		}
		if req.Header.Get("User-Agent") == "" {
			req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
		}

		resp, err := m.httpClient.Do(req)
		if err != nil {
			lastErr = err
			continue
		}

		if resp.StatusCode == http.StatusUnauthorized ||
			resp.StatusCode == http.StatusForbidden ||
			resp.StatusCode == http.StatusTooManyRequests ||
			resp.StatusCode == 503 ||
			resp.StatusCode == 520 ||
			resp.StatusCode == 521 ||
			resp.StatusCode == 522 ||
			resp.StatusCode == 525 {
			_ = resp.Body.Close()
			return nil, "", fmt.Errorf("%w: HTTP %d", errNeedsFallback, resp.StatusCode)
		}
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			_ = resp.Body.Close()
			lastErr = fmt.Errorf("HTTP %d", resp.StatusCode)
			if resp.StatusCode >= 400 && resp.StatusCode < 500 {
				return nil, "", fmt.Errorf("%w: HTTP %d", errNeedsFallback, resp.StatusCode)
			}
			continue
		}

		data, readErr := io.ReadAll(io.LimitReader(resp.Body, maxSinglePageBytes+1))
		contentType := resp.Header.Get("Content-Type")
		_ = resp.Body.Close()
		if readErr != nil {
			lastErr = readErr
			continue
		}
		if int64(len(data)) > maxSinglePageBytes {
			return nil, "", fmt.Errorf("%w: page exceeds 32 MB", errNeedsFallback)
		}

		ext, ok := detectImageExtension(data, contentType)
		if !ok {
			// Often means a Cloudflare HTML challenge returned HTTP 200.
			return nil, "", fmt.Errorf("%w: non-image response (content-type=%q)", errNeedsFallback, contentType)
		}
		return data, ext, nil
	}

	return nil, "", fmt.Errorf("%w: %v", errNeedsFallback, lastErr)
}

func detectImageExtension(data []byte, contentType string) (string, bool) {
	if len(data) < 12 {
		return "", false
	}
	switch {
	case bytes.HasPrefix(data, []byte{0xFF, 0xD8, 0xFF}):
		return "jpg", true
	case bytes.HasPrefix(data, []byte{0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A}):
		return "png", true
	case bytes.HasPrefix(data, []byte("GIF87a")) || bytes.HasPrefix(data, []byte("GIF89a")):
		return "gif", true
	case bytes.HasPrefix(data, []byte("RIFF")) && bytes.Equal(data[8:12], []byte("WEBP")):
		return "webp", true
	case bytes.HasPrefix(data, []byte("BM")):
		return "bmp", true
	case bytes.HasPrefix(data, []byte{0xFF, 0x0A}) || bytes.HasPrefix(data, []byte{0x00, 0x00, 0x00, 0x0C, 0x4A, 0x58, 0x4C, 0x20}):
		return "jxl", true
	case bytes.Equal(data[4:8], []byte("ftyp")):
		brand := string(data[8:12])
		if brand == "avif" || brand == "avis" {
			return "avif", true
		}
		if brand == "heic" || brand == "heix" || brand == "mif1" || brand == "msf1" {
			return "heic", true
		}
	}
	// Reject HTML/text/JSON explicitly even if content-type is missing.
	if strings.Contains(strings.ToLower(contentType), "text/html") {
		return "", false
	}
	return "", false
}

func (m *Manager) incrementCompleted(jobID string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if rec, ok := m.jobs[jobID]; ok {
		rec.snap.CompletedPages++
		rec.snap.UpdatedAt = time.Now().Unix()
	}
}

func (m *Manager) pruneLocked() {
	if len(m.jobs) < 100 {
		return
	}
	cutoff := time.Now().Add(-30 * time.Minute).Unix()
	for id, rec := range m.jobs {
		if rec.snap.Status != StatusQueued && rec.snap.Status != StatusRunning && rec.snap.UpdatedAt < cutoff {
			delete(m.jobs, id)
		}
	}
}

func newJobID() string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
