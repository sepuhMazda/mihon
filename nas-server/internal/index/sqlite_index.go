package index

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"

	"mihon-nas-server/internal/storage"
)

type Manifest struct {
	Revision int64                          `json:"revision"`
	Sources  map[string]map[string][]string `json:"sources"`
}

type ReindexStats struct {
	Added   int `json:"added"`
	Removed int `json:"removed"`
	Total   int `json:"total"`
}

type SyncMeta struct {
	Exists     bool   `json:"exists"`
	Revision   int64  `json:"revision"`
	SizeBytes  int64  `json:"size_bytes"`
	SHA256     string `json:"sha256,omitempty"`
	DeviceName string `json:"device_name,omitempty"`
	UpdatedAt  int64  `json:"updated_at"`
}

type SQLiteIndex struct {
	db *sql.DB
}

func Open(dbPath string) (*SQLiteIndex, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o755); err != nil {
		return nil, fmt.Errorf("create db dir: %w", err)
	}
	db, err := sql.Open("sqlite", dbPath+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)

	schema := `
	CREATE TABLE IF NOT EXISTS chapters (
		source_dir  TEXT NOT NULL,
		manga_dir   TEXT NOT NULL,
		chapter_dir TEXT NOT NULL,
		size_bytes  INTEGER NOT NULL DEFAULT 0,
		page_count  INTEGER NOT NULL DEFAULT 0,
		updated_at  INTEGER NOT NULL,
		PRIMARY KEY (source_dir, manga_dir, chapter_dir)
	);
	CREATE INDEX IF NOT EXISTS idx_chapters_source_manga ON chapters(source_dir, manga_dir);

	CREATE TABLE IF NOT EXISTS meta (
		key   TEXT PRIMARY KEY,
		value INTEGER NOT NULL
	);
	INSERT OR IGNORE INTO meta(key, value) VALUES ('revision', 1);

	CREATE TABLE IF NOT EXISTS sync_meta (
		id          INTEGER PRIMARY KEY CHECK (id = 1),
		revision    INTEGER NOT NULL DEFAULT 0,
		size_bytes  INTEGER NOT NULL DEFAULT 0,
		sha256      TEXT NOT NULL DEFAULT '',
		device_name TEXT NOT NULL DEFAULT '',
		updated_at  INTEGER NOT NULL DEFAULT 0
	);
	`
	if _, err := db.Exec(schema); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("init sqlite schema: %w", err)
	}
	return &SQLiteIndex{db: db}, nil
}

func (idx *SQLiteIndex) Close() error {
	return idx.db.Close()
}

func (idx *SQLiteIndex) UpsertChapter(ctx context.Context, sourceDir, mangaDir, chapterDir string, sizeBytes int64, pageCount int) error {
	tx, err := idx.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	_, err = tx.ExecContext(ctx, `
		INSERT INTO chapters(source_dir, manga_dir, chapter_dir, size_bytes, page_count, updated_at)
		VALUES (?, ?, ?, ?, ?, ?)
		ON CONFLICT(source_dir, manga_dir, chapter_dir) DO UPDATE SET
			size_bytes = excluded.size_bytes,
			page_count = excluded.page_count,
			updated_at = excluded.updated_at
	`, sourceDir, mangaDir, storage.NormalizeChapterBase(chapterDir), sizeBytes, pageCount, time.Now().Unix())
	if err != nil {
		return err
	}
	if err := bumpRevisionTx(ctx, tx); err != nil {
		return err
	}
	return tx.Commit()
}

func (idx *SQLiteIndex) DeleteChapter(ctx context.Context, sourceDir, mangaDir, chapterDir string) error {
	tx, err := idx.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	res, err := tx.ExecContext(ctx, `
		DELETE FROM chapters WHERE source_dir = ? AND manga_dir = ? AND chapter_dir = ?
	`, sourceDir, mangaDir, storage.NormalizeChapterBase(chapterDir))
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n > 0 {
		if err := bumpRevisionTx(ctx, tx); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (idx *SQLiteIndex) DeleteManga(ctx context.Context, sourceDir, mangaDir string) error {
	tx, err := idx.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	res, err := tx.ExecContext(ctx, `
		DELETE FROM chapters WHERE source_dir = ? AND manga_dir = ?
	`, sourceDir, mangaDir)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n > 0 {
		if err := bumpRevisionTx(ctx, tx); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (idx *SQLiteIndex) RenameManga(ctx context.Context, sourceDir, oldMangaDir, newMangaDir string) error {
	tx, err := idx.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	res, err := tx.ExecContext(ctx, `
		UPDATE OR REPLACE chapters SET manga_dir = ?, updated_at = ?
		WHERE source_dir = ? AND manga_dir = ?
	`, newMangaDir, time.Now().Unix(), sourceDir, oldMangaDir)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n > 0 {
		if err := bumpRevisionTx(ctx, tx); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (idx *SQLiteIndex) RenameChapter(ctx context.Context, sourceDir, mangaDir, oldChapterDir, newChapterDir string) error {
	tx, err := idx.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	res, err := tx.ExecContext(ctx, `
		UPDATE OR REPLACE chapters SET chapter_dir = ?, updated_at = ?
		WHERE source_dir = ? AND manga_dir = ? AND chapter_dir = ?
	`, storage.NormalizeChapterBase(newChapterDir), time.Now().Unix(), sourceDir, mangaDir, storage.NormalizeChapterBase(oldChapterDir))
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n > 0 {
		if err := bumpRevisionTx(ctx, tx); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (idx *SQLiteIndex) GetManifest(ctx context.Context) (Manifest, error) {
	m := Manifest{
		Sources: make(map[string]map[string][]string),
	}
	if err := idx.db.QueryRowContext(ctx, `SELECT value FROM meta WHERE key = 'revision'`).Scan(&m.Revision); err != nil {
		return m, err
	}

	rows, err := idx.db.QueryContext(ctx, `
		SELECT source_dir, manga_dir, chapter_dir
		FROM chapters
		ORDER BY source_dir, manga_dir, chapter_dir
	`)
	if err != nil {
		return m, err
	}
	defer rows.Close()

	for rows.Next() {
		var src, manga, ch string
		if err := rows.Scan(&src, &manga, &ch); err != nil {
			return m, err
		}
		mangas, ok := m.Sources[src]
		if !ok {
			mangas = make(map[string][]string)
			m.Sources[src] = mangas
		}
		mangas[manga] = append(mangas[manga], ch)
	}
	return m, rows.Err()
}

func (idx *SQLiteIndex) Count(ctx context.Context) (int, error) {
	var total int
	err := idx.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM chapters`).Scan(&total)
	return total, err
}

func (idx *SQLiteIndex) ReplaceAll(ctx context.Context, entries []storage.ChapterEntry) (ReindexStats, error) {
	var stats ReindexStats
	tx, err := idx.db.BeginTx(ctx, nil)
	if err != nil {
		return stats, err
	}
	defer func() { _ = tx.Rollback() }()

	type key struct{ s, m, c string }
	existing := make(map[key]struct{})
	rows, err := tx.QueryContext(ctx, `SELECT source_dir, manga_dir, chapter_dir FROM chapters`)
	if err != nil {
		return stats, err
	}
	for rows.Next() {
		var k key
		if err := rows.Scan(&k.s, &k.m, &k.c); err != nil {
			_ = rows.Close()
			return stats, err
		}
		existing[k] = struct{}{}
	}
	_ = rows.Close()

	seen := make(map[key]struct{}, len(entries))
	for _, e := range entries {
		k := key{e.SourceDir, e.MangaDir, storage.NormalizeChapterBase(e.ChapterDir)}
		seen[k] = struct{}{}
		if _, ok := existing[k]; !ok {
			stats.Added++
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO chapters(source_dir, manga_dir, chapter_dir, size_bytes, page_count, updated_at)
			VALUES (?, ?, ?, ?, 0, ?)
			ON CONFLICT(source_dir, manga_dir, chapter_dir) DO UPDATE SET
				size_bytes = excluded.size_bytes,
				updated_at = excluded.updated_at
		`, k.s, k.m, k.c, e.SizeBytes, e.ModTime); err != nil {
			return stats, err
		}
	}

	for k := range existing {
		if _, ok := seen[k]; !ok {
			stats.Removed++
			if _, err := tx.ExecContext(ctx, `
				DELETE FROM chapters WHERE source_dir = ? AND manga_dir = ? AND chapter_dir = ?
			`, k.s, k.m, k.c); err != nil {
				return stats, err
			}
		}
	}

	stats.Total = len(seen)
	if stats.Added > 0 || stats.Removed > 0 {
		if err := bumpRevisionTx(ctx, tx); err != nil {
			return stats, err
		}
	}
	if err := tx.Commit(); err != nil {
		return stats, err
	}
	return stats, nil
}

func bumpRevisionTx(ctx context.Context, tx *sql.Tx) error {
	_, err := tx.ExecContext(ctx, `UPDATE meta SET value = value + 1 WHERE key = 'revision'`)
	return err
}

func (idx *SQLiteIndex) GetSyncMeta(ctx context.Context) (SyncMeta, error) {
	var m SyncMeta
	err := idx.db.QueryRowContext(ctx, `
		SELECT revision, size_bytes, sha256, device_name, updated_at
		FROM sync_meta WHERE id = 1
	`).Scan(&m.Revision, &m.SizeBytes, &m.SHA256, &m.DeviceName, &m.UpdatedAt)
	if err == sql.ErrNoRows {
		return SyncMeta{Exists: false}, nil
	}
	if err != nil {
		return SyncMeta{}, err
	}
	m.Exists = m.Revision > 0 && m.SizeBytes > 0
	return m, nil
}

func (idx *SQLiteIndex) UpdateSyncMeta(ctx context.Context, sizeBytes int64, sha256Hex, deviceName string) (SyncMeta, error) {
	now := time.Now().Unix()
	_, err := idx.db.ExecContext(ctx, `
		INSERT INTO sync_meta(id, revision, size_bytes, sha256, device_name, updated_at)
		VALUES (1, 1, ?, ?, ?, ?)
		ON CONFLICT(id) DO UPDATE SET
			revision = sync_meta.revision + 1,
			size_bytes = excluded.size_bytes,
			sha256 = excluded.sha256,
			device_name = excluded.device_name,
			updated_at = excluded.updated_at
	`, sizeBytes, sha256Hex, deviceName, now)
	if err != nil {
		return SyncMeta{}, err
	}
	return idx.GetSyncMeta(ctx)
}
