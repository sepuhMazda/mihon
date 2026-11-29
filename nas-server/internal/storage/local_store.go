package storage

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"time"

	"mihon-nas-server/internal/cbz"
)

type LocalStore struct {
	rootDir string
}

func NewLocalStore(rootDir string) (*LocalStore, error) {
	if err := os.MkdirAll(rootDir, 0o755); err != nil {
		return nil, err
	}
	return &LocalStore{rootDir: rootDir}, nil
}

func (s *LocalStore) Health(_ context.Context) HealthInfo {
	if _, err := os.Stat(s.rootDir); err != nil {
		return HealthInfo{OK: false, Error: err.Error()}
	}
	var st syscall.Statfs_t
	if err := syscall.Statfs(s.rootDir, &st); err != nil {
		return HealthInfo{OK: true}
	}
	return HealthInfo{
		OK:         true,
		FreeBytes:  uint64(st.Bavail) * uint64(st.Bsize),
		TotalBytes: uint64(st.Blocks) * uint64(st.Bsize),
	}
}

func (s *LocalStore) chapterPath(sourceDir, mangaDir, chapterDir string) string {
	base := NormalizeChapterBase(chapterDir)
	return filepath.Join(s.rootDir, sourceDir, mangaDir, base+".cbz")
}

func (s *LocalStore) PutChapterStream(_ context.Context, sourceDir, mangaDir, chapterDir string, src io.Reader, maxBytes int64) (int64, int, error) {
	if err := ValidateSegment(sourceDir); err != nil {
		return 0, 0, err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return 0, 0, err
	}
	base := NormalizeChapterBase(chapterDir)
	if err := ValidateSegment(base); err != nil {
		return 0, 0, err
	}

	destDir := filepath.Join(s.rootDir, sourceDir, mangaDir)
	if err := os.MkdirAll(destDir, 0o755); err != nil {
		return 0, 0, err
	}
	finalPath := filepath.Join(destDir, base+".cbz")
	tmpPath := finalPath + ".tmp"

	dst, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_RDWR|os.O_TRUNC, 0o644)
	if err != nil {
		return 0, 0, err
	}
	n, copyErr := io.Copy(dst, io.LimitReader(src, maxBytes+1))
	if copyErr != nil {
		_ = dst.Close()
		_ = os.Remove(tmpPath)
		return 0, 0, copyErr
	}
	if n > maxBytes {
		_ = dst.Close()
		_ = os.Remove(tmpPath)
		return 0, 0, ErrTooLarge
	}

	pages, inspectErr := cbz.InspectReaderAt(dst, n)
	closeErr := dst.Close()
	if inspectErr != nil {
		_ = os.Remove(tmpPath)
		return 0, 0, fmt.Errorf("%w: %v", ErrInvalidCBZ, inspectErr)
	}
	if closeErr != nil {
		_ = os.Remove(tmpPath)
		return 0, 0, closeErr
	}

	if err := os.Rename(tmpPath, finalPath); err != nil {
		_ = os.Remove(tmpPath)
		return 0, 0, err
	}
	return n, len(pages), nil
}

func (s *LocalStore) ChapterSize(_ context.Context, sourceDir, mangaDir, chapterDir string) (int64, error) {
	if err := ValidateSegment(sourceDir); err != nil {
		return 0, err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return 0, err
	}
	base := NormalizeChapterBase(chapterDir)
	if err := ValidateSegment(base); err != nil {
		return 0, err
	}
	info, err := os.Stat(s.chapterPath(sourceDir, mangaDir, base))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return 0, ErrNotFound
		}
		return 0, err
	}
	return info.Size(), nil
}

func (s *LocalStore) CopyChapterToWriter(_ context.Context, sourceDir, mangaDir, chapterDir string, dst io.Writer) (int64, error) {
	if err := ValidateSegment(sourceDir); err != nil {
		return 0, err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return 0, err
	}
	base := NormalizeChapterBase(chapterDir)
	if err := ValidateSegment(base); err != nil {
		return 0, err
	}

	f, err := os.Open(s.chapterPath(sourceDir, mangaDir, base))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return 0, ErrNotFound
		}
		return 0, err
	}
	defer f.Close()
	return io.Copy(dst, f)
}

func (s *LocalStore) InspectChapterDirect(_ context.Context, sourceDir, mangaDir, chapterDir string) ([]cbz.PageInfo, error) {
	if err := ValidateSegment(sourceDir); err != nil {
		return nil, err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return nil, err
	}
	base := NormalizeChapterBase(chapterDir)
	if err := ValidateSegment(base); err != nil {
		return nil, err
	}
	f, err := os.Open(s.chapterPath(sourceDir, mangaDir, base))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, ErrNotFound
		}
		return nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	return cbz.InspectReaderAt(f, info.Size())
}

func (s *LocalStore) WriteChapterPageDirect(_ context.Context, sourceDir, mangaDir, chapterDir string, index int, w io.Writer, onHeaders func(contentType string, size uint64)) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return err
	}
	base := NormalizeChapterBase(chapterDir)
	if err := ValidateSegment(base); err != nil {
		return err
	}
	f, err := os.Open(s.chapterPath(sourceDir, mangaDir, base))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return ErrNotFound
		}
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	return cbz.WritePageFromReaderAt(f, info.Size(), index, w, onHeaders)
}

func (s *LocalStore) DeleteChapter(_ context.Context, sourceDir, mangaDir, chapterDir string) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return err
	}
	base := NormalizeChapterBase(chapterDir)
	if err := ValidateSegment(base); err != nil {
		return err
	}

	err := os.Remove(s.chapterPath(sourceDir, mangaDir, base))
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	_ = removeIfEmpty(filepath.Join(s.rootDir, sourceDir, mangaDir))
	_ = removeIfEmpty(filepath.Join(s.rootDir, sourceDir))
	return nil
}

func (s *LocalStore) DeleteManga(_ context.Context, sourceDir, mangaDir string) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return err
	}
	if err := os.RemoveAll(filepath.Join(s.rootDir, sourceDir, mangaDir)); err != nil {
		return err
	}
	_ = removeIfEmpty(filepath.Join(s.rootDir, sourceDir))
	return nil
}

func (s *LocalStore) RenameManga(_ context.Context, sourceDir, oldMangaDir, newMangaDir string) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(oldMangaDir); err != nil {
		return err
	}
	if err := ValidateSegment(newMangaDir); err != nil {
		return err
	}
	oldPath := filepath.Join(s.rootDir, sourceDir, oldMangaDir)
	newPath := filepath.Join(s.rootDir, sourceDir, newMangaDir)
	if _, err := os.Stat(oldPath); errors.Is(err, os.ErrNotExist) {
		return ErrNotFound
	}
	return os.Rename(oldPath, newPath)
}

func (s *LocalStore) RenameChapter(_ context.Context, sourceDir, mangaDir, oldChapterDir, newChapterDir string) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return err
	}
	oldBase := NormalizeChapterBase(oldChapterDir)
	newBase := NormalizeChapterBase(newChapterDir)
	if err := ValidateSegment(oldBase); err != nil {
		return err
	}
	if err := ValidateSegment(newBase); err != nil {
		return err
	}
	oldPath := s.chapterPath(sourceDir, mangaDir, oldBase)
	newPath := s.chapterPath(sourceDir, mangaDir, newBase)
	if _, err := os.Stat(oldPath); errors.Is(err, os.ErrNotExist) {
		return ErrNotFound
	}
	return os.Rename(oldPath, newPath)
}

func (s *LocalStore) WalkChapters(_ context.Context) ([]ChapterEntry, error) {
	var out []ChapterEntry
	sources, err := os.ReadDir(s.rootDir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return out, nil
		}
		return nil, err
	}
	for _, srcEntry := range sources {
		if !srcEntry.IsDir() || strings.HasPrefix(srcEntry.Name(), ".") || srcEntry.Name() == "_sync" {
			continue
		}
		mangas, err := os.ReadDir(filepath.Join(s.rootDir, srcEntry.Name()))
		if err != nil {
			continue
		}
		for _, mangaEntry := range mangas {
			if !mangaEntry.IsDir() || strings.HasPrefix(mangaEntry.Name(), ".") {
				continue
			}
			chapters, err := os.ReadDir(filepath.Join(s.rootDir, srcEntry.Name(), mangaEntry.Name()))
			if err != nil {
				continue
			}
			for _, chEntry := range chapters {
				if chEntry.IsDir() || strings.HasPrefix(chEntry.Name(), ".") {
					continue
				}
				name := chEntry.Name()
				if !strings.HasSuffix(strings.ToLower(name), ".cbz") || strings.HasSuffix(name, ".tmp") {
					continue
				}
				info, err := chEntry.Info()
				if err != nil {
					continue
				}
				out = append(out, ChapterEntry{
					SourceDir:  srcEntry.Name(),
					MangaDir:   mangaEntry.Name(),
					ChapterDir: name[:len(name)-4],
					SizeBytes:  info.Size(),
					ModTime:    info.ModTime().Unix(),
				})
			}
		}
	}
	return out, nil
}

func (s *LocalStore) PutSyncSnapshot(_ context.Context, data []byte) error {
	syncDir := filepath.Join(s.rootDir, "_sync")
	historyDir := filepath.Join(syncDir, "history")
	if err := os.MkdirAll(historyDir, 0o755); err != nil {
		return err
	}

	finalPath := filepath.Join(syncDir, "library_latest.tachibk")
	tmpPath := finalPath + ".tmp"
	if err := os.WriteFile(tmpPath, data, 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, finalPath); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}

	// Best-effort versioned history (keep last 5 snapshots).
	histName := fmt.Sprintf("library_%s.tachibk", time.Now().UTC().Format("20060102-150405"))
	_ = os.WriteFile(filepath.Join(historyDir, histName), data, 0o644)
	if entries, err := os.ReadDir(historyDir); err == nil {
		var names []string
		for _, e := range entries {
			if !e.IsDir() && strings.HasSuffix(e.Name(), ".tachibk") {
				names = append(names, e.Name())
			}
		}
		sort.Strings(names)
		for len(names) > 5 {
			_ = os.Remove(filepath.Join(historyDir, names[0]))
			names = names[1:]
		}
	}
	return nil
}

func (s *LocalStore) GetSyncSnapshot(_ context.Context) ([]byte, error) {
	data, err := os.ReadFile(filepath.Join(s.rootDir, "_sync", "library_latest.tachibk"))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, ErrNotFound
		}
		return nil, err
	}
	return data, nil
}

func (s *LocalStore) PutSyncFile(_ context.Context, filename string, data []byte) error {
	if err := ValidateSegment(filename); err != nil {
		return err
	}
	syncDir := filepath.Join(s.rootDir, "_sync")
	if err := os.MkdirAll(syncDir, 0o755); err != nil {
		return err
	}
	finalPath := filepath.Join(syncDir, filename)
	tmpPath := finalPath + ".tmp"
	if err := os.WriteFile(tmpPath, data, 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, finalPath); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	return nil
}

func (s *LocalStore) GetSyncFile(_ context.Context, filename string) ([]byte, error) {
	if err := ValidateSegment(filename); err != nil {
		return nil, err
	}
	data, err := os.ReadFile(filepath.Join(s.rootDir, "_sync", filename))
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, ErrNotFound
		}
		return nil, err
	}
	return data, nil
}

func (s *LocalStore) Close() error { return nil }

func removeIfEmpty(dir string) error {
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) > 0 {
		return err
	}
	return os.Remove(dir)
}
