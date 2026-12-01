package api

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strconv"
	"strings"
	"time"

	"mihon-nas-server/internal/cache"
	"mihon-nas-server/internal/cbz"
	"mihon-nas-server/internal/fetcher"
	"mihon-nas-server/internal/index"
	"mihon-nas-server/internal/storage"
	"mihon-nas-server/internal/translate"
)

const ServerVersion = "1.7.0"

type Server struct {
	apiToken       string
	maxUploadBytes int64
	store          storage.Store
	idx            *index.SQLiteIndex
	readCache      *cache.ChapterCache
	fetchMgr       *fetcher.Manager
	translator     *translate.Service
	translateJobs  *translate.JobManager
	mux            *http.ServeMux
}

func NewServer(
	apiToken string,
	maxUploadBytes int64,
	store storage.Store,
	idx *index.SQLiteIndex,
	readCache *cache.ChapterCache,
	fetchMgr *fetcher.Manager,
	translator *translate.Service,
	translateJobs ...*translate.JobManager,
) (*Server, error) {
	var jobsMgr *translate.JobManager
	if len(translateJobs) > 0 {
		jobsMgr = translateJobs[0]
	}
	s := &Server{
		apiToken:       apiToken,
		maxUploadBytes: maxUploadBytes,
		store:          store,
		idx:            idx,
		readCache:      readCache,
		fetchMgr:       fetchMgr,
		translator:     translator,
		translateJobs:  jobsMgr,
		mux:            http.NewServeMux(),
	}
	s.routes()
	return s, nil
}

func (s *Server) routes() {
	s.mux.HandleFunc("/api/v1/health", s.withAuth(s.handleHealth))
	s.mux.HandleFunc("/api/v1/manifest", s.withAuth(s.handleManifest))
	s.mux.HandleFunc("/api/v1/chapter", s.withAuth(s.handleChapter))
	s.mux.HandleFunc("/api/v1/chapter/pages", s.withAuth(s.handleChapterPages))
	s.mux.HandleFunc("/api/v1/chapter/page", s.withAuth(s.handleChapterPage))
	s.mux.HandleFunc("/api/v1/manga", s.withAuth(s.handleManga))
	s.mux.HandleFunc("/api/v1/rename", s.withAuth(s.handleRename))
	s.mux.HandleFunc("/api/v1/reindex", s.withAuth(s.handleReindex))
	s.mux.HandleFunc("/api/v1/jobs/fetch", s.withAuth(s.handleSubmitFetchJob))
	s.mux.HandleFunc("/api/v1/jobs/", s.withAuth(s.handleGetFetchJob))
	s.mux.HandleFunc("/api/v1/jobs", s.withAuth(s.handleListFetchJobs))
	s.mux.HandleFunc("/api/v1/sync/library/meta", s.withAuth(s.handleSyncLibraryMeta))
	s.mux.HandleFunc("/api/v1/sync/library", s.withAuth(s.handleSyncLibrary))
	s.mux.HandleFunc("/api/v1/translate/status", s.withAuth(s.handleTranslateStatus))
	s.mux.HandleFunc("/api/v1/translate/config", s.withAuth(s.handleTranslateConfig))
	s.mux.HandleFunc("/api/v1/translate/models", s.withAuth(s.handleTranslateModels))
	s.mux.HandleFunc("/api/v1/translate/test", s.withAuth(s.handleTranslateTest))
	s.mux.HandleFunc("/api/v1/translate/page", s.withAuth(s.handleTranslatePage))
	s.mux.HandleFunc("/api/v1/translate/blocks", s.withAuth(s.handleTranslateBlocks))
	s.mux.HandleFunc("/api/v1/translate/vision", s.withAuth(s.handleTranslateVision))
	s.mux.HandleFunc("/api/v1/translate/manifest", s.withAuth(s.handleTranslateManifest))
	s.mux.HandleFunc("/api/v1/translate/chapter", s.withAuth(s.handleTranslateChapter))
	s.mux.HandleFunc("/api/v1/translate/jobs/", s.withAuth(s.handleTranslateJobByID))
	s.mux.HandleFunc("/api/v1/translate/jobs", s.withAuth(s.handleTranslateJobs))
	s.mux.HandleFunc("/api/v1/translate/client-log", s.withAuth(s.handleTranslateClientLog))
}

type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (r *statusRecorder) WriteHeader(code int) {
	r.status = code
	r.ResponseWriter.WriteHeader(code)
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
	s.mux.ServeHTTP(rec, r)

	if strings.HasPrefix(r.URL.Path, "/api/v1/translate/") || rec.status >= 400 {
		log.Printf("http %s %s status=%d elapsed=%s remote=%s",
			r.Method, r.URL.Path, rec.status, time.Since(start).Round(time.Millisecond), r.RemoteAddr)
	}
}

func (s *Server) withAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		auth := r.Header.Get("Authorization")
		const prefix = "Bearer "
		if !strings.HasPrefix(auth, prefix) {
			writeError(w, http.StatusUnauthorized, "missing bearer token")
			return
		}
		token := strings.TrimPrefix(auth, prefix)
		if subtle.ConstantTimeCompare([]byte(token), []byte(s.apiToken)) != 1 {
			writeError(w, http.StatusUnauthorized, "invalid api token")
			return
		}
		next(w, r)
	}
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	storeHealth := s.store.Health(r.Context())
	count, _ := s.idx.Count(r.Context())
	usedCache, maxCache := s.readCache.Stats()

	status := "ok"
	code := http.StatusOK
	if !storeHealth.OK {
		status = "degraded"
		code = http.StatusServiceUnavailable
	}

	writeJSON(w, code, map[string]any{
		"status":           status,
		"version":          ServerVersion,
		"storage_ok":       storeHealth.OK,
		"storage_error":    storeHealth.Error,
		"nas_free_bytes":   storeHealth.FreeBytes,
		"nas_total_bytes":  storeHealth.TotalBytes,
		"indexed_chapters": count,
		"cache_used_bytes": usedCache,
		"cache_max_bytes":  maxCache,
	})
}

func (s *Server) handleManifest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	m, err := s.idx.GetManifest(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	etag := fmt.Sprintf(`"rev-%d"`, m.Revision)
	w.Header().Set("ETag", etag)
	if r.Header.Get("If-None-Match") == etag {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	writeJSON(w, http.StatusOK, m)
}

func (s *Server) handleChapter(w http.ResponseWriter, r *http.Request) {
	sourceDir := r.URL.Query().Get("source")
	mangaDir := r.URL.Query().Get("manga")
	chapterDir := storage.NormalizeChapterBase(r.URL.Query().Get("chapter"))

	if err := validateChapterParams(sourceDir, mangaDir, chapterDir); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	switch r.Method {
	case http.MethodPut:
		s.handleUploadChapter(w, r, sourceDir, mangaDir, chapterDir)
	case http.MethodDelete:
		if err := s.store.DeleteChapter(r.Context(), sourceDir, mangaDir, chapterDir); err != nil {
			writeError(w, http.StatusBadGateway, fmt.Sprintf("delete failed: %v", err))
			return
		}
		s.readCache.Invalidate(cache.KeyFor(sourceDir, mangaDir, chapterDir))
		if err := s.idx.DeleteChapter(r.Context(), sourceDir, mangaDir, chapterDir); err != nil {
			log.Printf("index delete chapter error: %v", err)
		}
		writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
	default:
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleUploadChapter(w http.ResponseWriter, r *http.Request, sourceDir, mangaDir, chapterDir string) {
	written, pageCount, err := s.store.PutChapterStream(
		r.Context(),
		sourceDir,
		mangaDir,
		chapterDir,
		r.Body,
		s.maxUploadBytes,
	)
	if err != nil {
		switch {
		case errors.Is(err, storage.ErrTooLarge):
			writeError(w, http.StatusRequestEntityTooLarge, err.Error())
		case errors.Is(err, storage.ErrInvalidCBZ):
			writeError(w, http.StatusBadRequest, err.Error())
		default:
			writeError(w, http.StatusBadGateway, fmt.Sprintf("write to NAS failed: %v", err))
		}
		return
	}

	s.readCache.Invalidate(cache.KeyFor(sourceDir, mangaDir, chapterDir))

	if err := s.idx.UpsertChapter(r.Context(), sourceDir, mangaDir, chapterDir, written, pageCount); err != nil {
		writeError(w, http.StatusInternalServerError, fmt.Sprintf("update index failed: %v", err))
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"stored":     true,
		"source":     sourceDir,
		"manga":      mangaDir,
		"chapter":    chapterDir,
		"size_bytes": written,
		"page_count": pageCount,
	})
}

func (s *Server) handleChapterPages(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	sourceDir := r.URL.Query().Get("source")
	mangaDir := r.URL.Query().Get("manga")
	chapterDir := storage.NormalizeChapterBase(r.URL.Query().Get("chapter"))
	if err := validateChapterParams(sourceDir, mangaDir, chapterDir); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	// Skip RAM cache for chapters larger than the RAM cache budget to prevent OOM.
	if s.shouldReadDirect(r.Context(), sourceDir, mangaDir, chapterDir) {
		pages, err := s.store.InspectChapterDirect(r.Context(), sourceDir, mangaDir, chapterDir)
		if err != nil {
			if errors.Is(err, storage.ErrNotFound) {
				writeError(w, http.StatusNotFound, "chapter not found")
				return
			}
			writeError(w, http.StatusBadGateway, fmt.Sprintf("inspect chapter: %v", err))
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"pages": pages})
		return
	}

	localCBZ, err := s.fetchChapterCached(r, sourceDir, mangaDir, chapterDir)
	if err != nil {
		if errors.Is(err, storage.ErrNotFound) {
			writeError(w, http.StatusNotFound, "chapter not found")
			return
		}
		writeError(w, http.StatusBadGateway, fmt.Sprintf("fetch chapter: %v", err))
		return
	}

	pages, err := cbz.Inspect(localCBZ)
	if err != nil {
		s.readCache.Invalidate(cache.KeyFor(sourceDir, mangaDir, chapterDir))
		writeError(w, http.StatusInternalServerError, fmt.Sprintf("inspect cbz: %v", err))
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"pages": pages,
	})
}

func (s *Server) handleChapterPage(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	sourceDir := r.URL.Query().Get("source")
	mangaDir := r.URL.Query().Get("manga")
	chapterDir := storage.NormalizeChapterBase(r.URL.Query().Get("chapter"))
	if err := validateChapterParams(sourceDir, mangaDir, chapterDir); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	pageIndex, err := strconv.Atoi(r.URL.Query().Get("index"))
	if err != nil || pageIndex < 0 {
		writeError(w, http.StatusBadRequest, "invalid page index")
		return
	}

	headersSent := false
	onHeaders := func(contentType string, size uint64) {
		headersSent = true
		w.Header().Set("Content-Type", contentType)
		w.Header().Set("Cache-Control", "public, max-age=86400")
		if size > 0 {
			w.Header().Set("Content-Length", strconv.FormatUint(size, 10))
		}
		w.WriteHeader(http.StatusOK)
	}

	if s.shouldReadDirect(r.Context(), sourceDir, mangaDir, chapterDir) {
		err = s.store.WriteChapterPageDirect(r.Context(), sourceDir, mangaDir, chapterDir, pageIndex, w, onHeaders)
		if err != nil && !headersSent {
			if errors.Is(err, storage.ErrNotFound) {
				writeError(w, http.StatusNotFound, "chapter not found")
				return
			}
			writeError(w, http.StatusBadGateway, err.Error())
		}
		return
	}

	localCBZ, err := s.fetchChapterCached(r, sourceDir, mangaDir, chapterDir)
	if err != nil {
		if errors.Is(err, storage.ErrNotFound) {
			writeError(w, http.StatusNotFound, "chapter not found")
			return
		}
		writeError(w, http.StatusBadGateway, fmt.Sprintf("fetch chapter: %v", err))
		return
	}

	err = cbz.WritePage(localCBZ, pageIndex, w, onHeaders)
	if err != nil && !headersSent {
		writeError(w, http.StatusNotFound, err.Error())
	}
}

func (s *Server) handleManga(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodDelete {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	sourceDir := r.URL.Query().Get("source")
	mangaDir := r.URL.Query().Get("manga")
	if err := storage.ValidateSegment(sourceDir); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := storage.ValidateSegment(mangaDir); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	if err := s.store.DeleteManga(r.Context(), sourceDir, mangaDir); err != nil {
		writeError(w, http.StatusBadGateway, fmt.Sprintf("delete manga: %v", err))
		return
	}
	s.readCache.ClearAll()
	if err := s.idx.DeleteManga(r.Context(), sourceDir, mangaDir); err != nil {
		log.Printf("index delete manga error: %v", err)
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
}

type renameRequest struct {
	Type      string `json:"type"` // "manga" or "chapter"
	SourceDir string `json:"source"`
	MangaDir  string `json:"manga"`
	OldName   string `json:"old_name"`
	NewName   string `json:"new_name"`
}

func (s *Server) handleRename(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	var req renameRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json")
		return
	}
	switch req.Type {
	case "manga":
		if err := s.store.RenameManga(r.Context(), req.SourceDir, req.OldName, req.NewName); err != nil {
			if errors.Is(err, storage.ErrNotFound) {
				writeError(w, http.StatusNotFound, "manga not found")
				return
			}
			writeError(w, http.StatusBadGateway, err.Error())
			return
		}
		s.readCache.ClearAll()
		if err := s.idx.RenameManga(r.Context(), req.SourceDir, req.OldName, req.NewName); err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"renamed": true})
	case "chapter":
		if err := s.store.RenameChapter(r.Context(), req.SourceDir, req.MangaDir, req.OldName, req.NewName); err != nil {
			if errors.Is(err, storage.ErrNotFound) {
				writeError(w, http.StatusNotFound, "chapter not found")
				return
			}
			writeError(w, http.StatusBadGateway, err.Error())
			return
		}
		s.readCache.Invalidate(cache.KeyFor(req.SourceDir, req.MangaDir, req.OldName))
		s.readCache.Invalidate(cache.KeyFor(req.SourceDir, req.MangaDir, req.NewName))
		if err := s.idx.RenameChapter(r.Context(), req.SourceDir, req.MangaDir, req.OldName, req.NewName); err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"renamed": true})
	default:
		writeError(w, http.StatusBadRequest, "type must be 'manga' or 'chapter'")
	}
}

func (s *Server) handleReindex(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Minute)
	defer cancel()
	entries, err := s.store.WalkChapters(ctx)
	if err != nil {
		writeError(w, http.StatusBadGateway, fmt.Sprintf("walk storage: %v", err))
		return
	}
	stats, err := s.idx.ReplaceAll(ctx, entries)
	if err != nil {
		writeError(w, http.StatusInternalServerError, fmt.Sprintf("update index: %v", err))
		return
	}
	writeJSON(w, http.StatusOK, stats)
}

func (s *Server) handleSubmitFetchJob(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.fetchMgr == nil {
		writeError(w, http.StatusServiceUnavailable, "server-side fetch is disabled")
		return
	}
	var req fetcher.FetchRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 4<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json payload")
		return
	}
	snap, err := s.fetchMgr.Submit(req)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusAccepted, snap)
}

func (s *Server) handleGetFetchJob(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.fetchMgr == nil {
		writeError(w, http.StatusNotFound, "job not found")
		return
	}
	jobID := strings.TrimPrefix(r.URL.Path, "/api/v1/jobs/")
	if jobID == "" || strings.Contains(jobID, "/") {
		writeError(w, http.StatusBadRequest, "invalid job id")
		return
	}
	snap, ok := s.fetchMgr.Get(jobID)
	if !ok {
		writeError(w, http.StatusNotFound, "job not found")
		return
	}
	writeJSON(w, http.StatusOK, snap)
}

func (s *Server) handleListFetchJobs(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.fetchMgr == nil {
		writeJSON(w, http.StatusOK, map[string]any{"jobs": []any{}})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"jobs": s.fetchMgr.List()})
}

func (s *Server) handleSyncLibraryMeta(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	meta, err := s.idx.GetSyncMeta(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	// If SQLite was recreated while a snapshot already exists on NAS, recover metadata automatically.
	if !meta.Exists {
		if data, err := s.store.GetSyncSnapshot(r.Context()); err == nil && len(data) > 0 {
			sum := sha256.Sum256(data)
			if recovered, uErr := s.idx.UpdateSyncMeta(r.Context(), int64(len(data)), hex.EncodeToString(sum[:]), "recovered"); uErr == nil {
				meta = recovered
			}
		}
	}
	writeJSON(w, http.StatusOK, meta)
}

func (s *Server) handleSyncLibrary(w http.ResponseWriter, r *http.Request) {
	const maxSyncBytes = 64 * 1024 * 1024
	switch r.Method {
	case http.MethodGet:
		data, err := s.store.GetSyncSnapshot(r.Context())
		if err != nil {
			if errors.Is(err, storage.ErrNotFound) {
				writeError(w, http.StatusNotFound, "no library snapshot stored yet")
				return
			}
			writeError(w, http.StatusBadGateway, fmt.Sprintf("read sync snapshot: %v", err))
			return
		}
		meta, _ := s.idx.GetSyncMeta(r.Context())
		w.Header().Set("Content-Type", "application/gzip")
		w.Header().Set("Content-Length", strconv.Itoa(len(data)))
		w.Header().Set("X-Sync-Revision", strconv.FormatInt(meta.Revision, 10))
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(data)

	case http.MethodPut:
		data, err := io.ReadAll(io.LimitReader(r.Body, maxSyncBytes+1))
		if err != nil {
			writeError(w, http.StatusBadRequest, fmt.Sprintf("read body: %v", err))
			return
		}
		if len(data) > maxSyncBytes {
			writeError(w, http.StatusRequestEntityTooLarge, "sync snapshot exceeds 64 MB limit")
			return
		}
		// Mihon/Jihon .tachibk files are always gzip-compressed protobuf (magic bytes 1F 8B).
		if len(data) < 2 || data[0] != 0x1F || data[1] != 0x8B {
			writeError(w, http.StatusBadRequest, "invalid tachibk gzip snapshot")
			return
		}
		if err := s.store.PutSyncSnapshot(r.Context(), data); err != nil {
			writeError(w, http.StatusBadGateway, fmt.Sprintf("store sync snapshot: %v", err))
			return
		}
		sum := sha256.Sum256(data)
		deviceName := strings.TrimSpace(r.Header.Get("X-Device-Name"))
		if len(deviceName) > 64 {
			deviceName = deviceName[:64]
		}
		meta, err := s.idx.UpdateSyncMeta(r.Context(), int64(len(data)), hex.EncodeToString(sum[:]), deviceName)
		if err != nil {
			writeError(w, http.StatusInternalServerError, fmt.Sprintf("update sync meta: %v", err))
			return
		}
		writeJSON(w, http.StatusOK, meta)

	default:
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleTranslateStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeJSON(w, http.StatusOK, translate.Status{Enabled: false})
		return
	}
	writeJSON(w, http.StatusOK, s.translator.Status(r.Context()))
}

func (s *Server) handleTranslatePage(w http.ResponseWriter, r *http.Request) {
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translation store unavailable")
		return
	}
	switch r.Method {
	case http.MethodGet:
		pageHash := strings.TrimSpace(r.URL.Query().Get("hash"))
		targetLang := strings.TrimSpace(r.URL.Query().Get("lang"))
		if pageHash == "" || targetLang == "" {
			writeError(w, http.StatusBadRequest, "hash and lang query parameters are required")
			return
		}
		tr, ok, err := s.translator.GetCached(r.Context(), pageHash, targetLang)
		if err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		if !ok {
			writeError(w, http.StatusNotFound, "translation not cached")
			return
		}
		writeJSON(w, http.StatusOK, tr)
	case http.MethodPut:
		var req translate.PageTranslation
		if err := json.NewDecoder(io.LimitReader(r.Body, 4<<20)).Decode(&req); err != nil {
			writeError(w, http.StatusBadRequest, "invalid json payload")
			return
		}
		if req.PageHash == "" {
			req.PageHash = strings.TrimSpace(r.URL.Query().Get("hash"))
		}
		if req.TargetLang == "" {
			req.TargetLang = strings.TrimSpace(r.URL.Query().Get("lang"))
		}
		saved, err := s.translator.SaveManualPage(r.Context(), req)
		if err != nil {
			log.Printf("translate PUT page failed hash=%s: %v", req.PageHash, err)
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		log.Printf("translate PUT manual edit hash=%s lang=%s blocks=%d", saved.PageHash[:minInt(12, len(saved.PageHash))], saved.TargetLang, len(saved.Blocks))
		writeJSON(w, http.StatusOK, saved)
	case http.MethodDelete:
		pageHash := strings.TrimSpace(r.URL.Query().Get("hash"))
		targetLang := strings.TrimSpace(r.URL.Query().Get("lang"))
		if pageHash == "" || targetLang == "" {
			writeError(w, http.StatusBadRequest, "hash and lang query parameters are required")
			return
		}
		if err := s.translator.DeleteCached(r.Context(), pageHash, targetLang); err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
	default:
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleTranslateBlocks(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	var req translate.TranslateBlocksRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 4<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json payload")
		return
	}
	if strings.TrimSpace(req.PageHash) == "" {
		writeError(w, http.StatusBadRequest, "page_hash is required")
		return
	}
	start := time.Now()
	tr, err := s.translator.TranslateBlocks(r.Context(), req)
	if err != nil {
		log.Printf("translate blocks FAILED hash=%s lang=%s blocks=%d elapsed=%s err=%v",
			req.PageHash[:minInt(12, len(req.PageHash))], req.TargetLang, len(req.Blocks), time.Since(start).Round(time.Millisecond), err)
		if errors.Is(err, translate.ErrTranslatorDisabled) {
			writeError(w, http.StatusServiceUnavailable, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, err.Error())
		return
	}
	log.Printf("translate blocks OK hash=%s lang=%s blocks=%d cached=%v engine=%s elapsed=%s",
		tr.PageHash[:minInt(12, len(tr.PageHash))], tr.TargetLang, len(tr.Blocks), tr.Cached, tr.Engine, time.Since(start).Round(time.Millisecond))
	writeJSON(w, http.StatusOK, tr)
}

func (s *Server) handleTranslateVision(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	var req translate.TranslateVisionRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 16<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json payload")
		return
	}
	if strings.TrimSpace(req.PageHash) == "" {
		writeError(w, http.StatusBadRequest, "page_hash is required")
		return
	}
	start := time.Now()
	tr, err := s.translator.TranslateVision(r.Context(), req)
	if err != nil {
		log.Printf("translate vision FALLBACK/ERR hash=%s lang=%s elapsed=%s err=%v",
			req.PageHash[:minInt(12, len(req.PageHash))], req.TargetLang, time.Since(start).Round(time.Millisecond), err)
		if errors.Is(err, translate.ErrNeedsOCRFallback) {
			writeJSON(w, http.StatusUnprocessableEntity, map[string]any{
				"needs_ocr_fallback": true,
				"error":              err.Error(),
			})
			return
		}
		writeError(w, http.StatusBadGateway, err.Error())
		return
	}
	log.Printf("translate vision OK hash=%s lang=%s blocks=%d cached=%v elapsed=%s",
		tr.PageHash[:minInt(12, len(tr.PageHash))], tr.TargetLang, len(tr.Blocks), tr.Cached, time.Since(start).Round(time.Millisecond))
	writeJSON(w, http.StatusOK, tr)
}

func (s *Server) handleTranslateManifest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	manifest, err := s.translator.ChapterManifest(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, manifest)
}

func (s *Server) handleTranslateChapter(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPut {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	var req translate.ChapterRecord
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json payload")
		return
	}
	if err := validateChapterParams(req.SourceDir, req.MangaDir, req.ChapterDir); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := s.translator.MarkChapterTranslated(r.Context(), req); err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"marked": true})
}

func (s *Server) handleTranslateClientLog(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	var payload struct {
		Level   string `json:"level"`
		Message string `json:"message"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8<<10)).Decode(&payload); err != nil {
		writeError(w, http.StatusBadRequest, "invalid json payload")
		return
	}
	log.Printf("client-translate [%s]: %s", strings.ToUpper(strings.TrimSpace(payload.Level)), strings.TrimSpace(payload.Message))
	writeJSON(w, http.StatusOK, map[string]any{"logged": true})
}

func (s *Server) handleTranslateConfig(w http.ResponseWriter, r *http.Request) {
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, s.translator.GetConfigView())
	case http.MethodPut:
		var req translate.ConfigUpdateRequest
		if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&req); err != nil {
			writeError(w, http.StatusBadRequest, "invalid json payload: "+err.Error())
			return
		}
		view, err := s.translator.UpdateConfig(req)
		if err != nil {
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		log.Printf("translate config UPDATED base_url=%s text=%s fallbacks=%d vision=%s timeout=%ds",
			view.BaseURL, view.TextModel, len(view.TextFallbackModels), view.VisionModel, view.TimeoutSec)
		writeJSON(w, http.StatusOK, view)
	case http.MethodDelete:
		view, err := s.translator.ResetConfig()
		if err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		log.Printf("translate config RESET to env defaults text=%s", view.TextModel)
		writeJSON(w, http.StatusOK, view)
	default:
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleTranslateModels(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	models, err := s.translator.ListModels(r.Context())
	if err != nil {
		log.Printf("translate models fetch FAILED: %v", err)
		writeError(w, http.StatusBadGateway, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, models)
}

func (s *Server) handleTranslateTest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.translator == nil {
		writeError(w, http.StatusServiceUnavailable, "translator unavailable")
		return
	}
	var req translate.TestRequest
	if r.Body != nil {
		_ = json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&req)
	}
	res := s.translator.TestTranslation(r.Context(), req)
	log.Printf("translate test ok=%v model=%s fallback=%v latency=%dms err=%s",
		res.OK, res.ModelUsed, res.FallbackUsed, res.LatencyMs, res.Error)
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleTranslateJobs(w http.ResponseWriter, r *http.Request) {
	if s.translateJobs == nil {
		writeError(w, http.StatusServiceUnavailable, "translation job manager unavailable")
		return
	}
	switch r.Method {
	case http.MethodGet:
		activeOnly := strings.EqualFold(r.URL.Query().Get("active_only"), "true") || r.URL.Query().Get("active_only") == "1"
		jobs, err := s.translateJobs.ListJobs(r.Context(), activeOnly)
		if err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, translate.JobsResponse{Jobs: jobs})
	case http.MethodPost:
		var req translate.SubmitJobRequest
		if err := json.NewDecoder(io.LimitReader(r.Body, 16<<20)).Decode(&req); err != nil {
			writeError(w, http.StatusBadRequest, "invalid json payload: "+err.Error())
			return
		}
		if err := validateChapterParams(req.SourceDir, req.MangaDir, storage.NormalizeChapterBase(req.ChapterDir)); err != nil {
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		snap, err := s.translateJobs.Submit(r.Context(), req)
		if err != nil {
			if errors.Is(err, translate.ErrTranslatorDisabled) {
				writeError(w, http.StatusServiceUnavailable, err.Error())
				return
			}
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		log.Printf("translate job QUEUED id=%s manga=%q chapter=%q pages=%d initial_done=%d",
			snap.JobID, snap.MangaTitle, snap.ChapterName, snap.TotalPages, snap.CompletedPages)
		writeJSON(w, http.StatusAccepted, snap)
	case http.MethodDelete:
		cancelled, err := s.translateJobs.CancelAll(r.Context())
		if err != nil {
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
		log.Printf("translate jobs CANCELLED ALL count=%d", cancelled)
		writeJSON(w, http.StatusOK, map[string]any{"cancelled": cancelled})
	default:
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

func (s *Server) handleTranslateJobByID(w http.ResponseWriter, r *http.Request) {
	if s.translateJobs == nil {
		writeError(w, http.StatusServiceUnavailable, "translation job manager unavailable")
		return
	}
	jobID := strings.TrimPrefix(r.URL.Path, "/api/v1/translate/jobs/")
	jobID = strings.Trim(jobID, "/")
	if jobID == "" {
		writeError(w, http.StatusBadRequest, "job_id is required")
		return
	}
	if r.Method != http.MethodDelete {
		writeError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	cancelled, err := s.translateJobs.CancelJob(r.Context(), jobID)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	log.Printf("translate job CANCEL id=%s found=%v", jobID, cancelled)
	writeJSON(w, http.StatusOK, map[string]any{"cancelled": cancelled})
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

func (s *Server) shouldReadDirect(ctx context.Context, sourceDir, mangaDir, chapterDir string) bool {
	_, maxBytes := s.readCache.Stats()
	if maxBytes <= 0 {
		return true
	}
	// If already cached, never hit SMB to check size.
	if s.readCache.Has(cache.KeyFor(sourceDir, mangaDir, chapterDir)) {
		return false
	}
	size, err := s.store.ChapterSize(ctx, sourceDir, mangaDir, chapterDir)
	if err != nil {
		return false
	}
	return size > maxBytes
}

func (s *Server) fetchChapterCached(r *http.Request, sourceDir, mangaDir, chapterDir string) (string, error) {
	key := cache.KeyFor(sourceDir, mangaDir, chapterDir)
	return s.readCache.GetOrFetch(r.Context(), key, func(ctx context.Context, dst io.Writer) (int64, error) {
		return s.store.CopyChapterToWriter(ctx, sourceDir, mangaDir, chapterDir, dst)
	})
}

func validateChapterParams(sourceDir, mangaDir, chapterDir string) error {
	if err := storage.ValidateSegment(sourceDir); err != nil {
		return fmt.Errorf("invalid source: %w", err)
	}
	if err := storage.ValidateSegment(mangaDir); err != nil {
		return fmt.Errorf("invalid manga: %w", err)
	}
	if err := storage.ValidateSegment(chapterDir); err != nil {
		return fmt.Errorf("invalid chapter: %w", err)
	}
	return nil
}

func writeJSON(w http.ResponseWriter, code int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeError(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}
