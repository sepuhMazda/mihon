package storage

import (
	"context"
	"errors"
	"fmt"
	"io"
	"strings"

	"mihon-nas-server/internal/cbz"
)

var (
	ErrNotFound    = errors.New("chapter or directory not found")
	ErrInvalidPath = errors.New("invalid path segment")
	ErrTooLarge    = errors.New("chapter exceeds max upload limit")
	ErrInvalidCBZ  = errors.New("invalid cbz archive")
)

type ChapterEntry struct {
	SourceDir  string
	MangaDir   string
	ChapterDir string
	SizeBytes  int64
	ModTime    int64
}

type HealthInfo struct {
	OK         bool   `json:"ok"`
	Error      string `json:"error,omitempty"`
	FreeBytes  uint64 `json:"free_bytes,omitempty"`
	TotalBytes uint64 `json:"total_bytes,omitempty"`
}

type Store interface {
	Health(ctx context.Context) HealthInfo
	// PutChapterStream streams the CBZ directly to backend storage, validates ZIP integrity
	// via ReaderAt on the written temp file, then atomically renames it into place.
	PutChapterStream(ctx context.Context, sourceDir, mangaDir, chapterDir string, src io.Reader, maxBytes int64) (sizeBytes int64, pageCount int, err error)
	ChapterSize(ctx context.Context, sourceDir, mangaDir, chapterDir string) (int64, error)
	CopyChapterToWriter(ctx context.Context, sourceDir, mangaDir, chapterDir string, dst io.Writer) (int64, error)
	InspectChapterDirect(ctx context.Context, sourceDir, mangaDir, chapterDir string) ([]cbz.PageInfo, error)
	WriteChapterPageDirect(ctx context.Context, sourceDir, mangaDir, chapterDir string, index int, w io.Writer, onHeaders func(contentType string, size uint64)) error
	DeleteChapter(ctx context.Context, sourceDir, mangaDir, chapterDir string) error
	DeleteManga(ctx context.Context, sourceDir, mangaDir string) error
	RenameManga(ctx context.Context, sourceDir, oldMangaDir, newMangaDir string) error
	RenameChapter(ctx context.Context, sourceDir, mangaDir, oldChapterDir, newChapterDir string) error
	WalkChapters(ctx context.Context) ([]ChapterEntry, error)
	PutSyncSnapshot(ctx context.Context, data []byte) error
	GetSyncSnapshot(ctx context.Context) ([]byte, error)
	PutSyncFile(ctx context.Context, filename string, data []byte) error
	GetSyncFile(ctx context.Context, filename string) ([]byte, error)
	Close() error
}

// ValidateSegment ensures a single directory/chapter name cannot escape the root directory.
func ValidateSegment(segment string) error {
	if segment == "" || segment == "." || segment == ".." {
		return fmt.Errorf("%w: %q", ErrInvalidPath, segment)
	}
	if strings.ContainsAny(segment, "/\\\x00") {
		return fmt.Errorf("%w: %q", ErrInvalidPath, segment)
	}
	return nil
}

func NormalizeChapterBase(chapterDir string) string {
	return strings.TrimSuffix(chapterDir, ".cbz")
}
