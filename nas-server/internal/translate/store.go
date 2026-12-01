package translate

import (
	"bytes"
	"compress/gzip"
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"

	"mihon-nas-server/internal/storage"
)

type Block struct {
	Box        [4]float64 `json:"box"`
	Original   string     `json:"original"`
	Translated string     `json:"translated"`
	BgColor    string     `json:"bg_color,omitempty"`
	TextColor  string     `json:"text_color,omitempty"`
}

type PageTranslation struct {
	PageHash   string  `json:"page_hash"`
	TargetLang string  `json:"target_lang"`
	SourceLang string  `json:"source_lang"`
	Engine     string  `json:"engine"`
	Blocks     []Block `json:"blocks"`
	UpdatedAt  int64   `json:"updated_at"`
	Cached     bool    `json:"cached,omitempty"`
}

type ChapterRecord struct {
	SourceDir  string `json:"source"`
	MangaDir   string `json:"manga"`
	ChapterDir string `json:"chapter"`
	TargetLang string `json:"target_lang"`
	PagesDone  int    `json:"pages_done"`
	TotalPages int    `json:"total_pages"`
	UpdatedAt  int64  `json:"updated_at"`
}

type ChapterProgressInfo struct {
	PagesDone  int   `json:"pages_done"`
	TotalPages int   `json:"total_pages"`
	UpdatedAt  int64 `json:"updated_at"`
}

type TranslatedChaptersManifest struct {
	Languages map[string]map[string]map[string][]string                        `json:"languages"`
	Details   map[string]map[string]map[string]map[string]ChapterProgressInfo `json:"details,omitempty"`
}

type Store struct {
	db         *sql.DB
	dbPath     string
	backupWork string
	nasStore   storage.Store

	backupMu    sync.Mutex
	backupTimer *time.Timer
	closed      bool
}

func OpenStore(dbPath, backupWorkDir string, nasStore storage.Store) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o755); err != nil {
		return nil, fmt.Errorf("create translation db dir: %w", err)
	}

	// Auto-recover from NAS backup if local DB doesn't exist yet.
	if _, err := os.Stat(dbPath); os.IsNotExist(err) && nasStore != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		if data, rErr := nasStore.GetSyncFile(ctx, "translations.db"); rErr == nil && len(data) > 0 {
			if wErr := os.WriteFile(dbPath, data, 0o644); wErr == nil {
				log.Printf("recovered translations.db from NAS (%d bytes)", len(data))
			}
		}
		cancel()
	}

	db, err := sql.Open("sqlite", dbPath+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)

	schema := `
	CREATE TABLE IF NOT EXISTS translations (
		page_hash   TEXT NOT NULL,
		target_lang TEXT NOT NULL,
		source_lang TEXT NOT NULL DEFAULT 'auto',
		engine      TEXT NOT NULL DEFAULT '',
		blocks_gzip BLOB NOT NULL,
		updated_at  INTEGER NOT NULL,
		PRIMARY KEY (page_hash, target_lang)
	);
	CREATE INDEX IF NOT EXISTS idx_translations_updated ON translations(updated_at);

	CREATE TABLE IF NOT EXISTS translated_chapters (
		source_dir  TEXT NOT NULL,
		manga_dir   TEXT NOT NULL,
		chapter_dir TEXT NOT NULL,
		target_lang TEXT NOT NULL,
		pages_done  INTEGER NOT NULL DEFAULT 0,
		total_pages INTEGER NOT NULL DEFAULT 0,
		updated_at  INTEGER NOT NULL,
		PRIMARY KEY (source_dir, manga_dir, chapter_dir, target_lang)
	);
	CREATE INDEX IF NOT EXISTS idx_translated_chapters_lang ON translated_chapters(target_lang, source_dir, manga_dir);

	CREATE TABLE IF NOT EXISTS translation_jobs (
		job_id          TEXT PRIMARY KEY,
		source_dir      TEXT NOT NULL,
		manga_dir       TEXT NOT NULL,
		chapter_dir     TEXT NOT NULL,
		manga_title     TEXT NOT NULL DEFAULT '',
		chapter_name    TEXT NOT NULL DEFAULT '',
		manga_id        INTEGER NOT NULL DEFAULT 0,
		chapter_id      INTEGER NOT NULL DEFAULT 0,
		target_lang     TEXT NOT NULL,
		source_lang     TEXT NOT NULL DEFAULT 'auto',
		status          TEXT NOT NULL DEFAULT 'queued',
		total_pages     INTEGER NOT NULL DEFAULT 0,
		completed_pages INTEGER NOT NULL DEFAULT 0,
		failed_pages    INTEGER NOT NULL DEFAULT 0,
		last_error      TEXT NOT NULL DEFAULT '',
		created_at      INTEGER NOT NULL,
		updated_at      INTEGER NOT NULL
	);
	CREATE INDEX IF NOT EXISTS idx_translation_jobs_status ON translation_jobs(status, created_at);

	CREATE TABLE IF NOT EXISTS translation_job_pages (
		job_id      TEXT NOT NULL,
		page_index  INTEGER NOT NULL,
		page_hash   TEXT NOT NULL,
		blocks_gzip BLOB NOT NULL,
		status      TEXT NOT NULL DEFAULT 'pending',
		error       TEXT NOT NULL DEFAULT '',
		PRIMARY KEY (job_id, page_index)
	);
	CREATE INDEX IF NOT EXISTS idx_job_pages_status ON translation_job_pages(job_id, status, page_index);
	`
	if _, err := db.Exec(schema); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("init translations schema: %w", err)
	}

	return &Store{
		db:         db,
		dbPath:     dbPath,
		backupWork: backupWorkDir,
		nasStore:   nasStore,
	}, nil
}

func (s *Store) Close() error {
	s.backupMu.Lock()
	s.closed = true
	if s.backupTimer != nil {
		s.backupTimer.Stop()
	}
	s.backupMu.Unlock()
	return s.db.Close()
}

func (s *Store) Get(ctx context.Context, pageHash, targetLang string) (*PageTranslation, bool, error) {
	var (
		sourceLang string
		engine     string
		compressed []byte
		updatedAt  int64
	)
	err := s.db.QueryRowContext(ctx, `
		SELECT source_lang, engine, blocks_gzip, updated_at
		FROM translations
		WHERE page_hash = ? AND target_lang = ?
	`, strings.ToLower(pageHash), strings.ToLower(targetLang)).Scan(&sourceLang, &engine, &compressed, &updatedAt)
	if err == sql.ErrNoRows {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}

	blocks, err := gunzipBlocks(compressed)
	if err != nil {
		return nil, false, fmt.Errorf("decode cached translation: %w", err)
	}
	return &PageTranslation{
		PageHash:   strings.ToLower(pageHash),
		TargetLang: strings.ToLower(targetLang),
		SourceLang: sourceLang,
		Engine:     engine,
		Blocks:     blocks,
		UpdatedAt:  updatedAt,
		Cached:     true,
	}, true, nil
}

func (s *Store) Put(ctx context.Context, tr PageTranslation) error {
	compressed, err := gzipBlocks(tr.Blocks)
	if err != nil {
		return err
	}
	now := tr.UpdatedAt
	if now == 0 {
		now = time.Now().Unix()
	}
	_, err = s.db.ExecContext(ctx, `
		INSERT INTO translations(page_hash, target_lang, source_lang, engine, blocks_gzip, updated_at)
		VALUES (?, ?, ?, ?, ?, ?)
		ON CONFLICT(page_hash, target_lang) DO UPDATE SET
			source_lang = excluded.source_lang,
			engine      = excluded.engine,
			blocks_gzip = excluded.blocks_gzip,
			updated_at  = excluded.updated_at
	`, strings.ToLower(tr.PageHash), strings.ToLower(tr.TargetLang), tr.SourceLang, tr.Engine, compressed, now)
	if err != nil {
		return err
	}
	s.scheduleBackupToNAS()
	return nil
}

func (s *Store) Delete(ctx context.Context, pageHash, targetLang string) error {
	_, err := s.db.ExecContext(ctx, `
		DELETE FROM translations WHERE page_hash = ? AND target_lang = ?
	`, strings.ToLower(pageHash), strings.ToLower(targetLang))
	if err == nil {
		s.scheduleBackupToNAS()
	}
	return err
}

func (s *Store) Count(ctx context.Context) (int, error) {
	var total int
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM translations`).Scan(&total)
	return total, err
}

func (s *Store) PutChapterRecord(ctx context.Context, rec ChapterRecord) error {
	now := rec.UpdatedAt
	if now == 0 {
		now = time.Now().Unix()
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO translated_chapters(source_dir, manga_dir, chapter_dir, target_lang, pages_done, total_pages, updated_at)
		VALUES (?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(source_dir, manga_dir, chapter_dir, target_lang) DO UPDATE SET
			pages_done  = MAX(translated_chapters.pages_done, excluded.pages_done),
			total_pages = MAX(translated_chapters.total_pages, excluded.total_pages),
			updated_at  = excluded.updated_at
	`, rec.SourceDir, rec.MangaDir, storage.NormalizeChapterBase(rec.ChapterDir), strings.ToLower(rec.TargetLang), rec.PagesDone, rec.TotalPages, now)
	if err != nil {
		return err
	}
	s.scheduleBackupToNAS()
	return nil
}

func (s *Store) ChapterManifest(ctx context.Context) (TranslatedChaptersManifest, error) {
	manifest := TranslatedChaptersManifest{
		Languages: make(map[string]map[string]map[string][]string),
		Details:   make(map[string]map[string]map[string]map[string]ChapterProgressInfo),
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT target_lang, source_dir, manga_dir, chapter_dir, pages_done, total_pages, updated_at
		FROM translated_chapters
		ORDER BY target_lang, source_dir, manga_dir, chapter_dir
	`)
	if err != nil {
		return manifest, err
	}
	defer rows.Close()

	for rows.Next() {
		var (
			lang, src, manga, ch string
			pagesDone, totalPages int
			updatedAt             int64
		)
		if err := rows.Scan(&lang, &src, &manga, &ch, &pagesDone, &totalPages, &updatedAt); err != nil {
			return manifest, err
		}
		if manifest.Languages[lang] == nil {
			manifest.Languages[lang] = make(map[string]map[string][]string)
		}
		if manifest.Languages[lang][src] == nil {
			manifest.Languages[lang][src] = make(map[string][]string)
		}
		manifest.Languages[lang][src][manga] = append(manifest.Languages[lang][src][manga], ch)

		if manifest.Details[lang] == nil {
			manifest.Details[lang] = make(map[string]map[string]map[string]ChapterProgressInfo)
		}
		if manifest.Details[lang][src] == nil {
			manifest.Details[lang][src] = make(map[string]map[string]ChapterProgressInfo)
		}
		if manifest.Details[lang][src][manga] == nil {
			manifest.Details[lang][src][manga] = make(map[string]ChapterProgressInfo)
		}
		manifest.Details[lang][src][manga][ch] = ChapterProgressInfo{
			PagesDone:  pagesDone,
			TotalPages: totalPages,
			UpdatedAt:  updatedAt,
		}
	}
	return manifest, rows.Err()
}

func (s *Store) scheduleBackupToNAS() {
	if s.nasStore == nil || s.backupWork == "" {
		return
	}
	s.backupMu.Lock()
	defer s.backupMu.Unlock()
	if s.closed {
		return
	}
	if s.backupTimer != nil {
		s.backupTimer.Reset(30 * time.Second)
		return
	}
	s.backupTimer = time.AfterFunc(30*time.Second, func() {
		s.backupToNASNow()
	})
}

func (s *Store) backupToNASNow() {
	if err := os.MkdirAll(s.backupWork, 0o755); err != nil {
		return
	}
	snapPath := filepath.Join(s.backupWork, fmt.Sprintf("translations_snap_%d.db", time.Now().UnixNano()))
	defer func() { _ = os.Remove(snapPath) }()

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// VACUUM INTO creates a consistent standalone SQLite snapshot inside RAM tmpfs (/run).
	if _, err := s.db.ExecContext(ctx, fmt.Sprintf("VACUUM INTO '%s'", strings.ReplaceAll(snapPath, "'", "''"))); err != nil {
		log.Printf("translation db snapshot failed: %v", err)
		return
	}
	data, err := os.ReadFile(snapPath)
	if err != nil {
		return
	}
	if err := s.nasStore.PutSyncFile(ctx, "translations.db", data); err != nil {
		log.Printf("translation db NAS backup failed: %v", err)
		return
	}
	log.Printf("backed up translations.db to NAS (%d bytes)", len(data))
}

func gzipBlocks(blocks []Block) ([]byte, error) {
	raw, err := json.Marshal(blocks)
	if err != nil {
		return nil, err
	}
	var buf bytes.Buffer
	gw := gzip.NewWriter(&buf)
	if _, err := gw.Write(raw); err != nil {
		_ = gw.Close()
		return nil, err
	}
	if err := gw.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

func gunzipBlocks(data []byte) ([]Block, error) {
	gr, err := gzip.NewReader(bytes.NewReader(data))
	if err != nil {
		return nil, err
	}
	defer gr.Close()
	raw, err := io.ReadAll(gr)
	if err != nil {
		return nil, err
	}
	var blocks []Block
	if err := json.Unmarshal(raw, &blocks); err != nil {
		return nil, err
	}
	return blocks, nil
}
