package translate

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"fmt"
	"log"
	"strings"
	"sync"
	"time"

	"mihon-nas-server/internal/storage"
)

const (
	JobStatusQueued    = "queued"
	JobStatusRunning   = "running"
	JobStatusCompleted = "completed"
	JobStatusFailed    = "failed"
	JobStatusCancelled = "cancelled"
)

type JobPageInput struct {
	Index         int     `json:"index"`
	PageHash      string  `json:"page_hash"`
	Blocks        []Block `json:"blocks"`
	AlreadyCached bool    `json:"already_cached,omitempty"`
}

type SubmitJobRequest struct {
	SourceDir   string         `json:"source"`
	MangaDir    string         `json:"manga"`
	ChapterDir  string         `json:"chapter"`
	MangaTitle  string         `json:"manga_title"`
	ChapterName string         `json:"chapter_name"`
	MangaID     int64          `json:"manga_id"`
	ChapterID   int64          `json:"chapter_id"`
	TargetLang  string         `json:"target_lang"`
	SourceLang  string         `json:"source_lang"`
	Pages       []JobPageInput `json:"pages"`
}

type JobSnapshot struct {
	JobID          string `json:"job_id"`
	SourceDir      string `json:"source"`
	MangaDir       string `json:"manga"`
	ChapterDir     string `json:"chapter"`
	MangaTitle     string `json:"manga_title"`
	ChapterName    string `json:"chapter_name"`
	MangaID        int64  `json:"manga_id"`
	ChapterID      int64  `json:"chapter_id"`
	TargetLang     string `json:"target_lang"`
	SourceLang     string `json:"source_lang"`
	Status         string `json:"status"`
	TotalPages     int    `json:"total_pages"`
	CompletedPages int    `json:"completed_pages"`
	FailedPages    int    `json:"failed_pages"`
	LastError      string `json:"last_error,omitempty"`
	CreatedAt      int64  `json:"created_at"`
	UpdatedAt      int64  `json:"updated_at"`
}

type JobsResponse struct {
	Jobs []JobSnapshot `json:"jobs"`
}

type JobManager struct {
	svc   *Service
	store *Store

	workerCtx    context.Context
	workerCancel context.CancelFunc
	wakeCh       chan struct{}
	doneCh       chan struct{}

	mu           sync.Mutex
	activeJobID  string
	activeCancel context.CancelFunc
	cancelledIDs map[string]struct{}
}

func NewJobManager(svc *Service, store *Store) *JobManager {
	ctx, cancel := context.WithCancel(context.Background())
	m := &JobManager{
		svc:          svc,
		store:        store,
		workerCtx:    ctx,
		workerCancel: cancel,
		wakeCh:       make(chan struct{}, 1),
		doneCh:       make(chan struct{}),
		cancelledIDs: make(map[string]struct{}),
	}

	// Recover any jobs interrupted by a server restart back to queued state.
	now := time.Now().Unix()
	if _, err := store.db.Exec(
		`UPDATE translation_jobs SET status = ?, updated_at = ? WHERE status = ?`,
		JobStatusQueued, now, JobStatusRunning,
	); err != nil {
		log.Printf("translate job recovery warning: %v", err)
	}
	// Prune finished jobs older than 7 days to keep translations.db compact.
	cutoff := time.Now().Add(-7 * 24 * time.Hour).Unix()
	_, _ = store.db.Exec(
		`DELETE FROM translation_jobs WHERE status IN (?, ?, ?) AND updated_at < ?`,
		JobStatusCompleted, JobStatusFailed, JobStatusCancelled, cutoff,
	)

	go m.workerLoop()
	m.signalWake()
	return m
}

func (m *JobManager) Close() {
	m.workerCancel()
	<-m.doneCh
}

func (m *JobManager) Submit(ctx context.Context, req SubmitJobRequest) (JobSnapshot, error) {
	if len(req.Pages) == 0 {
		return JobSnapshot{}, fmt.Errorf("pages must not be empty")
	}
	if !m.svc.IsEnabled() {
		return JobSnapshot{}, ErrTranslatorDisabled
	}

	chapterDir := storage.NormalizeChapterBase(req.ChapterDir)
	targetLang := normalizeLang(req.TargetLang)
	sourceLang := strings.TrimSpace(req.SourceLang)
	if sourceLang == "" {
		sourceLang = "auto"
	}
	mangaTitle := strings.TrimSpace(req.MangaTitle)
	if mangaTitle == "" {
		mangaTitle = req.MangaDir
	}
	chapterName := strings.TrimSpace(req.ChapterName)
	if chapterName == "" {
		chapterName = chapterDir
	}

	// Idempotent deduplication: return existing queued/running job for the same chapter + language.
	if existing, ok, err := m.findActiveJob(ctx, req.SourceDir, req.MangaDir, chapterDir, targetLang); err == nil && ok {
		return existing, nil
	}

	jobID := newJobID()
	now := time.Now().Unix()

	tx, err := m.store.db.BeginTx(ctx, nil)
	if err != nil {
		return JobSnapshot{}, fmt.Errorf("begin job tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	totalPages := len(req.Pages)
	completedInitial := 0

	if _, err := tx.ExecContext(ctx, `
		INSERT INTO translation_jobs(
			job_id, source_dir, manga_dir, chapter_dir,
			manga_title, chapter_name, manga_id, chapter_id,
			target_lang, source_lang, status,
			total_pages, completed_pages, failed_pages, last_error,
			created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, '', ?, ?)
	`, jobID, req.SourceDir, req.MangaDir, chapterDir,
		mangaTitle, chapterName, req.MangaID, req.ChapterID,
		targetLang, sourceLang, JobStatusQueued,
		totalPages, now, now); err != nil {
		return JobSnapshot{}, fmt.Errorf("insert job: %w", err)
	}

	insertPageStmt, err := tx.PrepareContext(ctx, `
		INSERT OR REPLACE INTO translation_job_pages(job_id, page_index, page_hash, blocks_gzip, status, error)
		VALUES (?, ?, ?, ?, ?, '')
	`)
	if err != nil {
		return JobSnapshot{}, fmt.Errorf("prepare job page stmt: %w", err)
	}
	defer insertPageStmt.Close()

	checkCacheStmt, err := tx.PrepareContext(ctx, `
		SELECT 1 FROM translations WHERE page_hash = ? AND target_lang = ? LIMIT 1
	`)
	if err != nil {
		return JobSnapshot{}, fmt.Errorf("prepare cache check stmt: %w", err)
	}
	defer checkCacheStmt.Close()

	for i, p := range req.Pages {
		pageIdx := p.Index
		if pageIdx < 0 {
			pageIdx = i
		}
		hash := strings.ToLower(strings.TrimSpace(p.PageHash))
		isCached := p.AlreadyCached
		if !isCached && hash != "" {
			var dummy int
			if err := checkCacheStmt.QueryRowContext(ctx, hash, targetLang).Scan(&dummy); err == nil {
				isCached = true
			}
		}

		status := "pending"
		var blocksBlob []byte
		if isCached {
			status = "done"
			completedInitial++
			blocksBlob, _ = gzipBlocks(nil)
		} else {
			blocksBlob, err = gzipBlocks(p.Blocks)
			if err != nil {
				return JobSnapshot{}, fmt.Errorf("compress blocks for page %d: %w", pageIdx, err)
			}
		}

		if _, err := insertPageStmt.ExecContext(ctx, jobID, pageIdx, hash, blocksBlob, status); err != nil {
			return JobSnapshot{}, fmt.Errorf("insert job page %d: %w", pageIdx, err)
		}
	}

	finalStatus := JobStatusQueued
	if completedInitial >= totalPages {
		finalStatus = JobStatusCompleted
		if _, err := tx.ExecContext(ctx, `DELETE FROM translation_job_pages WHERE job_id = ?`, jobID); err != nil {
			return JobSnapshot{}, err
		}
	}
	if _, err := tx.ExecContext(ctx, `
		UPDATE translation_jobs SET status = ?, completed_pages = ?, updated_at = ? WHERE job_id = ?
	`, finalStatus, completedInitial, now, jobID); err != nil {
		return JobSnapshot{}, fmt.Errorf("update initial job counts: %w", err)
	}

	if err := tx.Commit(); err != nil {
		return JobSnapshot{}, fmt.Errorf("commit job: %w", err)
	}

	if completedInitial > 0 {
		_ = m.svc.MarkChapterTranslated(ctx, ChapterRecord{
			SourceDir:  req.SourceDir,
			MangaDir:   req.MangaDir,
			ChapterDir: chapterDir,
			TargetLang: targetLang,
			PagesDone:  completedInitial,
			TotalPages: totalPages,
		})
	}

	if finalStatus == JobStatusQueued {
		m.signalWake()
	}

	return JobSnapshot{
		JobID:          jobID,
		SourceDir:      req.SourceDir,
		MangaDir:       req.MangaDir,
		ChapterDir:     chapterDir,
		MangaTitle:     mangaTitle,
		ChapterName:    chapterName,
		MangaID:        req.MangaID,
		ChapterID:      req.ChapterID,
		TargetLang:     targetLang,
		SourceLang:     sourceLang,
		Status:         finalStatus,
		TotalPages:     totalPages,
		CompletedPages: completedInitial,
		FailedPages:    0,
		CreatedAt:      now,
		UpdatedAt:      now,
	}, nil
}

func (m *JobManager) ListJobs(ctx context.Context, activeOnly bool) ([]JobSnapshot, error) {
	var (
		rows *sql.Rows
		err  error
	)
	if activeOnly {
		rows, err = m.store.db.QueryContext(ctx, `
			SELECT job_id, source_dir, manga_dir, chapter_dir,
			       manga_title, chapter_name, manga_id, chapter_id,
			       target_lang, source_lang, status,
			       total_pages, completed_pages, failed_pages, last_error,
			       created_at, updated_at
			FROM translation_jobs
			WHERE status IN (?, ?)
			ORDER BY CASE WHEN status = ? THEN 0 ELSE 1 END, created_at ASC
		`, JobStatusRunning, JobStatusQueued, JobStatusRunning)
	} else {
		rows, err = m.store.db.QueryContext(ctx, `
			SELECT job_id, source_dir, manga_dir, chapter_dir,
			       manga_title, chapter_name, manga_id, chapter_id,
			       target_lang, source_lang, status,
			       total_pages, completed_pages, failed_pages, last_error,
			       created_at, updated_at
			FROM translation_jobs
			ORDER BY CASE WHEN status IN (?, ?) THEN 0 ELSE 1 END, updated_at DESC
			LIMIT 25
		`, JobStatusRunning, JobStatusQueued)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]JobSnapshot, 0)
	for rows.Next() {
		var j JobSnapshot
		if err := rows.Scan(
			&j.JobID, &j.SourceDir, &j.MangaDir, &j.ChapterDir,
			&j.MangaTitle, &j.ChapterName, &j.MangaID, &j.ChapterID,
			&j.TargetLang, &j.SourceLang, &j.Status,
			&j.TotalPages, &j.CompletedPages, &j.FailedPages, &j.LastError,
			&j.CreatedAt, &j.UpdatedAt,
		); err != nil {
			return nil, err
		}
		out = append(out, j)
	}
	return out, rows.Err()
}

func (m *JobManager) CancelJob(ctx context.Context, jobID string) (bool, error) {
	jobID = strings.TrimSpace(jobID)
	if jobID == "" {
		return false, fmt.Errorf("job_id is required")
	}

	m.mu.Lock()
	m.cancelledIDs[jobID] = struct{}{}
	if m.activeJobID == jobID && m.activeCancel != nil {
		m.activeCancel()
	}
	m.mu.Unlock()

	now := time.Now().Unix()
	res, err := m.store.db.ExecContext(ctx, `
		UPDATE translation_jobs
		SET status = ?, updated_at = ?
		WHERE job_id = ? AND status IN (?, ?)
	`, JobStatusCancelled, now, jobID, JobStatusQueued, JobStatusRunning)
	if err != nil {
		return false, err
	}
	_, _ = m.store.db.ExecContext(ctx, `DELETE FROM translation_job_pages WHERE job_id = ?`, jobID)
	affected, _ := res.RowsAffected()
	return affected > 0, nil
}

func (m *JobManager) CancelAll(ctx context.Context) (int64, error) {
	m.mu.Lock()
	if m.activeJobID != "" {
		m.cancelledIDs[m.activeJobID] = struct{}{}
	}
	if m.activeCancel != nil {
		m.activeCancel()
	}
	m.mu.Unlock()

	now := time.Now().Unix()
	res, err := m.store.db.ExecContext(ctx, `
		UPDATE translation_jobs
		SET status = ?, updated_at = ?
		WHERE status IN (?, ?)
	`, JobStatusCancelled, now, JobStatusQueued, JobStatusRunning)
	if err != nil {
		return 0, err
	}
	_, _ = m.store.db.ExecContext(ctx, `
		DELETE FROM translation_job_pages
		WHERE job_id IN (SELECT job_id FROM translation_jobs WHERE status = ?)
	`, JobStatusCancelled)
	affected, _ := res.RowsAffected()
	return affected, nil
}

func (m *JobManager) signalWake() {
	select {
	case m.wakeCh <- struct{}{}:
	default:
	}
}

func (m *JobManager) workerLoop() {
	defer close(m.doneCh)
	for {
		job, ok, err := m.nextQueuedJob()
		if err != nil {
			log.Printf("translate job worker poll error: %v", err)
			select {
			case <-m.workerCtx.Done():
				return
			case <-time.After(3 * time.Second):
			}
			continue
		}
		if !ok {
			select {
			case <-m.workerCtx.Done():
				return
			case <-m.wakeCh:
			}
			continue
		}
		m.processJob(job)
	}
}

func (m *JobManager) processJob(job JobSnapshot) {
	now := time.Now().Unix()
	if _, err := m.store.db.Exec(
		`UPDATE translation_jobs SET status = ?, updated_at = ? WHERE job_id = ? AND status = ?`,
		JobStatusRunning, now, job.JobID, JobStatusQueued,
	); err != nil {
		log.Printf("translate job %s failed to mark running: %v", job.JobID, err)
		return
	}

	jobCtx, jobCancel := context.WithCancel(m.workerCtx)
	m.mu.Lock()
	m.activeJobID = job.JobID
	m.activeCancel = jobCancel
	_, alreadyCancelled := m.cancelledIDs[job.JobID]
	m.mu.Unlock()

	defer func() {
		jobCancel()
		m.mu.Lock()
		if m.activeJobID == job.JobID {
			m.activeJobID = ""
			m.activeCancel = nil
		}
		delete(m.cancelledIDs, job.JobID)
		m.mu.Unlock()
	}()

	if alreadyCancelled {
		return
	}

	log.Printf("translate job %s START manga=%q chapter=%q pages=%d/%d lang=%s",
		job.JobID, job.MangaTitle, job.ChapterName, job.CompletedPages, job.TotalPages, job.TargetLang)

	completed := job.CompletedPages
	failed := job.FailedPages
	lastErr := job.LastError

	for {
		if jobCtx.Err() != nil {
			if m.isCancelled(job.JobID) {
				log.Printf("translate job %s CANCELLED at %d/%d", job.JobID, completed, job.TotalPages)
			} else {
				// Graceful server shutdown: revert back to queued so next startup resumes cleanly.
				_, _ = m.store.db.Exec(
					`UPDATE translation_jobs SET status = ?, updated_at = ? WHERE job_id = ? AND status = ?`,
					JobStatusQueued, time.Now().Unix(), job.JobID, JobStatusRunning,
				)
			}
			return
		}

		pageIdx, pageHash, blocks, ok, err := m.nextPendingPage(job.JobID)
		if err != nil {
			log.Printf("translate job %s load next page error: %v", job.JobID, err)
			break
		}
		if !ok {
			break
		}

		_, trErr := m.svc.TranslateBlocks(jobCtx, TranslateBlocksRequest{
			PageHash:   pageHash,
			TargetLang: job.TargetLang,
			SourceLang: job.SourceLang,
			Force:      false,
			Blocks:     blocks,
		})

		if jobCtx.Err() != nil {
			if m.isCancelled(job.JobID) {
				log.Printf("translate job %s CANCELLED mid-page %d", job.JobID, pageIdx)
			} else {
				_, _ = m.store.db.Exec(
					`UPDATE translation_jobs SET status = ?, updated_at = ? WHERE job_id = ? AND status = ?`,
					JobStatusQueued, time.Now().Unix(), job.JobID, JobStatusRunning,
				)
			}
			return
		}

		updateTs := time.Now().Unix()
		if trErr != nil {
			failed++
			lastErr = truncate(trErr.Error(), 240)
			_, _ = m.store.db.Exec(
				`UPDATE translation_job_pages SET status = 'failed', error = ? WHERE job_id = ? AND page_index = ?`,
				lastErr, job.JobID, pageIdx,
			)
			log.Printf("translate job %s page %d FAILED (%d/%d): %v", job.JobID, pageIdx, completed, job.TotalPages, trErr)
		} else {
			completed++
			_, _ = m.store.db.Exec(
				`UPDATE translation_job_pages SET status = 'done', error = '' WHERE job_id = ? AND page_index = ?`,
				job.JobID, pageIdx,
			)
			_ = m.svc.MarkChapterTranslated(m.workerCtx, ChapterRecord{
				SourceDir:  job.SourceDir,
				MangaDir:   job.MangaDir,
				ChapterDir: job.ChapterDir,
				TargetLang: job.TargetLang,
				PagesDone:  completed,
				TotalPages: job.TotalPages,
			})
		}

		_, _ = m.store.db.Exec(`
			UPDATE translation_jobs
			SET completed_pages = ?, failed_pages = ?, last_error = ?, updated_at = ?
			WHERE job_id = ? AND status = ?
		`, completed, failed, lastErr, updateTs, job.JobID, JobStatusRunning)
	}

	if m.isCancelled(job.JobID) {
		return
	}

	finalStatus := JobStatusCompleted
	if completed == 0 && failed > 0 {
		finalStatus = JobStatusFailed
	}
	_, _ = m.store.db.Exec(`
		UPDATE translation_jobs
		SET status = ?, completed_pages = ?, failed_pages = ?, last_error = ?, updated_at = ?
		WHERE job_id = ? AND status = ?
	`, finalStatus, completed, failed, lastErr, time.Now().Unix(), job.JobID, JobStatusRunning)
	_, _ = m.store.db.Exec(`DELETE FROM translation_job_pages WHERE job_id = ?`, job.JobID)

	log.Printf("translate job %s DONE status=%s completed=%d/%d failed=%d",
		job.JobID, finalStatus, completed, job.TotalPages, failed)
}

func (m *JobManager) isCancelled(jobID string) bool {
	m.mu.Lock()
	_, ok := m.cancelledIDs[jobID]
	m.mu.Unlock()
	if ok {
		return true
	}
	var status string
	if err := m.store.db.QueryRow(`SELECT status FROM translation_jobs WHERE job_id = ?`, jobID).Scan(&status); err == nil {
		return status == JobStatusCancelled
	}
	return false
}

func (m *JobManager) findActiveJob(ctx context.Context, sourceDir, mangaDir, chapterDir, targetLang string) (JobSnapshot, bool, error) {
	var j JobSnapshot
	err := m.store.db.QueryRowContext(ctx, `
		SELECT job_id, source_dir, manga_dir, chapter_dir,
		       manga_title, chapter_name, manga_id, chapter_id,
		       target_lang, source_lang, status,
		       total_pages, completed_pages, failed_pages, last_error,
		       created_at, updated_at
		FROM translation_jobs
		WHERE source_dir = ? AND manga_dir = ? AND chapter_dir = ? AND target_lang = ?
		  AND status IN (?, ?)
		LIMIT 1
	`, sourceDir, mangaDir, chapterDir, targetLang, JobStatusQueued, JobStatusRunning).Scan(
		&j.JobID, &j.SourceDir, &j.MangaDir, &j.ChapterDir,
		&j.MangaTitle, &j.ChapterName, &j.MangaID, &j.ChapterID,
		&j.TargetLang, &j.SourceLang, &j.Status,
		&j.TotalPages, &j.CompletedPages, &j.FailedPages, &j.LastError,
		&j.CreatedAt, &j.UpdatedAt,
	)
	if err == sql.ErrNoRows {
		return JobSnapshot{}, false, nil
	}
	if err != nil {
		return JobSnapshot{}, false, err
	}
	return j, true, nil
}

func (m *JobManager) nextQueuedJob() (JobSnapshot, bool, error) {
	var j JobSnapshot
	err := m.store.db.QueryRow(`
		SELECT job_id, source_dir, manga_dir, chapter_dir,
		       manga_title, chapter_name, manga_id, chapter_id,
		       target_lang, source_lang, status,
		       total_pages, completed_pages, failed_pages, last_error,
		       created_at, updated_at
		FROM translation_jobs
		WHERE status = ?
		ORDER BY created_at ASC
		LIMIT 1
	`, JobStatusQueued).Scan(
		&j.JobID, &j.SourceDir, &j.MangaDir, &j.ChapterDir,
		&j.MangaTitle, &j.ChapterName, &j.MangaID, &j.ChapterID,
		&j.TargetLang, &j.SourceLang, &j.Status,
		&j.TotalPages, &j.CompletedPages, &j.FailedPages, &j.LastError,
		&j.CreatedAt, &j.UpdatedAt,
	)
	if err == sql.ErrNoRows {
		return JobSnapshot{}, false, nil
	}
	if err != nil {
		return JobSnapshot{}, false, err
	}
	return j, true, nil
}

func (m *JobManager) nextPendingPage(jobID string) (int, string, []Block, bool, error) {
	var (
		pageIdx    int
		pageHash   string
		blocksBlob []byte
	)
	err := m.store.db.QueryRow(`
		SELECT page_index, page_hash, blocks_gzip
		FROM translation_job_pages
		WHERE job_id = ? AND status = 'pending'
		ORDER BY page_index ASC
		LIMIT 1
	`, jobID).Scan(&pageIdx, &pageHash, &blocksBlob)
	if err == sql.ErrNoRows {
		return 0, "", nil, false, nil
	}
	if err != nil {
		return 0, "", nil, false, err
	}
	blocks, err := gunzipBlocks(blocksBlob)
	if err != nil {
		return pageIdx, pageHash, nil, true, fmt.Errorf("gunzip page %d blocks: %w", pageIdx, err)
	}
	return pageIdx, pageHash, blocks, true, nil
}

func newJobID() string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	return "tr-" + hex.EncodeToString(b[:])
}
