package storage

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/hirochachacha/go-smb2"

	"mihon-nas-server/internal/cbz"
)

type SMBConfig struct {
	Host             string
	Port             int
	Share            string
	Username         string
	Password         string
	RootSubdir       string
	DialTimeout      time.Duration
	OpTimeout        time.Duration
	MaxConcurrentSMB int
}

type SMBStore struct {
	cfg SMBConfig

	mu      sync.Mutex
	conn    net.Conn
	session *smb2.Session
	share   *smb2.Share

	transferSem chan struct{}
}

func NewSMBStore(cfg SMBConfig) *SMBStore {
	if cfg.MaxConcurrentSMB < 1 {
		cfg.MaxConcurrentSMB = 2
	}
	return &SMBStore{
		cfg:         cfg,
		transferSem: make(chan struct{}, cfg.MaxConcurrentSMB),
	}
}

func (s *SMBStore) ensureConnectedLocked() (*smb2.Share, error) {
	if s.share != nil {
		return s.share, nil
	}
	addr := fmt.Sprintf("%s:%d", s.cfg.Host, s.cfg.Port)
	conn, err := net.DialTimeout("tcp", addr, s.cfg.DialTimeout)
	if err != nil {
		return nil, fmt.Errorf("smb dial %s: %w", addr, err)
	}
	_ = conn.SetDeadline(time.Now().Add(s.cfg.DialTimeout))

	d := &smb2.Dialer{
		Initiator: &smb2.NTLMInitiator{
			User:     s.cfg.Username,
			Password: s.cfg.Password,
		},
	}
	sess, err := d.Dial(conn)
	if err != nil {
		_ = conn.Close()
		return nil, fmt.Errorf("smb auth %s: %w", addr, err)
	}
	share, err := sess.Mount(s.cfg.Share)
	if err != nil {
		_ = sess.Logoff()
		_ = conn.Close()
		return nil, fmt.Errorf("smb mount %q: %w", s.cfg.Share, err)
	}
	_ = conn.SetDeadline(time.Time{})

	s.conn = conn
	s.session = sess
	s.share = share
	return share, nil
}

func (s *SMBStore) resetLocked() {
	if s.share != nil {
		_ = s.share.Umount()
		s.share = nil
	}
	if s.session != nil {
		_ = s.session.Logoff()
		s.session = nil
	}
	if s.conn != nil {
		_ = s.conn.Close()
		s.conn = nil
	}
}

func (s *SMBStore) withShare(ctx context.Context, fn func(share *smb2.Share) error) error {
	select {
	case s.transferSem <- struct{}{}:
		defer func() { <-s.transferSem }()
	case <-ctx.Done():
		return ctx.Err()
	}

	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		s.mu.Lock()
		share, err := s.ensureConnectedLocked()
		if err != nil {
			s.resetLocked()
			s.mu.Unlock()
			return err
		}
		if s.conn != nil && s.cfg.OpTimeout > 0 {
			_ = s.conn.SetDeadline(time.Now().Add(s.cfg.OpTimeout))
		}
		opErr := fn(share)
		if s.conn != nil {
			_ = s.conn.SetDeadline(time.Time{})
		}
		if opErr == nil {
			s.mu.Unlock()
			return nil
		}
		if isNonRetryableSMBError(opErr) {
			s.mu.Unlock()
			return opErr
		}
		lastErr = opErr
		s.resetLocked()
		s.mu.Unlock()
	}
	return lastErr
}

func isNonRetryableSMBError(err error) bool {
	return errors.Is(err, os.ErrNotExist) ||
		errors.Is(err, ErrNotFound) ||
		errors.Is(err, ErrInvalidPath) ||
		errors.Is(err, ErrTooLarge) ||
		errors.Is(err, ErrInvalidCBZ) ||
		errors.Is(err, os.ErrPermission)
}

func (s *SMBStore) joinPath(parts ...string) string {
	clean := make([]string, 0, len(parts)+1)
	if s.cfg.RootSubdir != "" {
		clean = append(clean, s.cfg.RootSubdir)
	}
	for _, p := range parts {
		if p != "" {
			clean = append(clean, p)
		}
	}
	return path.Join(clean...)
}

func (s *SMBStore) Health(ctx context.Context) HealthInfo {
	var info HealthInfo
	err := s.withShare(ctx, func(share *smb2.Share) error {
		root := s.joinPath()
		if root != "" {
			if err := share.MkdirAll(root, 0o755); err != nil {
				return err
			}
		}
		if st, err := share.Statfs(root); err == nil {
			blockSize := uint64(st.BlockSize())
			info.FreeBytes = st.FreeBlockCount() * blockSize
			info.TotalBytes = st.TotalBlockCount() * blockSize
		}
		return nil
	})
	if err != nil {
		info.OK = false
		info.Error = err.Error()
		return info
	}
	info.OK = true
	return info
}

// PutChapterStream streams the CBZ directly onto the NAS share without touching local Jetson disk,
// validates ZIP integrity via SMB ReadAt on the temp file, and atomically renames it to .cbz.
func (s *SMBStore) PutChapterStream(
	ctx context.Context,
	sourceDir, mangaDir, chapterDir string,
	src io.Reader,
	maxBytes int64,
) (int64, int, error) {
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

	select {
	case s.transferSem <- struct{}{}:
		defer func() { <-s.transferSem }()
	case <-ctx.Done():
		return 0, 0, ctx.Err()
	}

	dirPath := s.joinPath(sourceDir, mangaDir)
	finalPath := s.joinPath(sourceDir, mangaDir, base+".cbz")
	tmpPath := finalPath + ".tmp"

	s.mu.Lock()
	defer s.mu.Unlock()

	// Reconnect cleanly before consuming src if the idle SMB session was dropped by the router.
	var share *smb2.Share
	var dst *smb2.File
	var openErr error
	for attempt := 0; attempt < 2; attempt++ {
		share, openErr = s.ensureConnectedLocked()
		if openErr != nil {
			s.resetLocked()
			return 0, 0, openErr
		}
		if s.conn != nil && s.cfg.OpTimeout > 0 {
			_ = s.conn.SetDeadline(time.Now().Add(s.cfg.OpTimeout))
		}
		if err := share.MkdirAll(dirPath, 0o755); err != nil {
			openErr = fmt.Errorf("mkdir %q: %w", dirPath, err)
			s.resetLocked()
			continue
		}
		dst, openErr = share.OpenFile(tmpPath, os.O_CREATE|os.O_RDWR|os.O_TRUNC, 0o644)
		if openErr != nil {
			openErr = fmt.Errorf("create smb temp %q: %w", tmpPath, openErr)
			s.resetLocked()
			continue
		}
		break
	}
	if openErr != nil {
		return 0, 0, openErr
	}
	defer func() {
		if s.conn != nil {
			_ = s.conn.SetDeadline(time.Time{})
		}
	}()

	// Extend deadline for large streaming uploads directly to USB HDD.
	if s.conn != nil {
		_ = s.conn.SetDeadline(time.Now().Add(3 * time.Minute))
	}

	buf := make([]byte, 256*1024)
	n, copyErr := io.CopyBuffer(dst, io.LimitReader(src, maxBytes+1), buf)
	if copyErr != nil {
		_ = dst.Close()
		_ = share.Remove(tmpPath)
		s.resetLocked()
		return 0, 0, fmt.Errorf("stream to smb temp: %w", copyErr)
	}
	if n > maxBytes {
		_ = dst.Close()
		_ = share.Remove(tmpPath)
		return 0, 0, ErrTooLarge
	}

	pages, inspectErr := cbz.InspectReaderAt(dst, n)
	closeErr := dst.Close()
	if inspectErr != nil {
		_ = share.Remove(tmpPath)
		return 0, 0, fmt.Errorf("%w: %v", ErrInvalidCBZ, inspectErr)
	}
	if closeErr != nil {
		_ = share.Remove(tmpPath)
		s.resetLocked()
		return 0, 0, fmt.Errorf("close smb temp: %w", closeErr)
	}

	if err := share.Rename(tmpPath, finalPath); err != nil {
		_ = share.Remove(finalPath)
		if err2 := share.Rename(tmpPath, finalPath); err2 != nil {
			_ = share.Remove(tmpPath)
			return 0, 0, fmt.Errorf("rename smb temp to %q: %w", finalPath, err2)
		}
	}
	return n, len(pages), nil
}

func (s *SMBStore) ChapterSize(ctx context.Context, sourceDir, mangaDir, chapterDir string) (int64, error) {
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

	var size int64
	err := s.withShare(ctx, func(share *smb2.Share) error {
		info, err := share.Stat(s.joinPath(sourceDir, mangaDir, base+".cbz"))
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return ErrNotFound
			}
			return err
		}
		size = info.Size()
		return nil
	})
	return size, err
}

func (s *SMBStore) CopyChapterToWriter(ctx context.Context, sourceDir, mangaDir, chapterDir string, dst io.Writer) (int64, error) {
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

	var copied int64
	err := s.withShare(ctx, func(share *smb2.Share) error {
		targetPath := s.joinPath(sourceDir, mangaDir, base+".cbz")
		f, err := share.Open(targetPath)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return ErrNotFound
			}
			return err
		}
		defer f.Close()
		buf := make([]byte, 256*1024)
		n, err := io.CopyBuffer(dst, f, buf)
		copied = n
		return err
	})
	return copied, err
}

func (s *SMBStore) InspectChapterDirect(ctx context.Context, sourceDir, mangaDir, chapterDir string) ([]cbz.PageInfo, error) {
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

	var pages []cbz.PageInfo
	err := s.withShare(ctx, func(share *smb2.Share) error {
		f, err := share.Open(s.joinPath(sourceDir, mangaDir, base+".cbz"))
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
		p, err := cbz.InspectReaderAt(f, info.Size())
		if err != nil {
			return err
		}
		pages = p
		return nil
	})
	return pages, err
}

func (s *SMBStore) WriteChapterPageDirect(
	ctx context.Context,
	sourceDir, mangaDir, chapterDir string,
	index int,
	w io.Writer,
	onHeaders func(contentType string, size uint64),
) error {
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

	return s.withShare(ctx, func(share *smb2.Share) error {
		f, err := share.Open(s.joinPath(sourceDir, mangaDir, base+".cbz"))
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
	})
}

func (s *SMBStore) DeleteChapter(ctx context.Context, sourceDir, mangaDir, chapterDir string) error {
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

	return s.withShare(ctx, func(share *smb2.Share) error {
		targetPath := s.joinPath(sourceDir, mangaDir, base+".cbz")
		if err := share.Remove(targetPath); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		s.removeDirIfEmpty(share, s.joinPath(sourceDir, mangaDir))
		s.removeDirIfEmpty(share, s.joinPath(sourceDir))
		return nil
	})
}

func (s *SMBStore) DeleteManga(ctx context.Context, sourceDir, mangaDir string) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(mangaDir); err != nil {
		return err
	}

	return s.withShare(ctx, func(share *smb2.Share) error {
		mangaPath := s.joinPath(sourceDir, mangaDir)
		if err := share.RemoveAll(mangaPath); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		s.removeDirIfEmpty(share, s.joinPath(sourceDir))
		return nil
	})
}

func (s *SMBStore) RenameManga(ctx context.Context, sourceDir, oldMangaDir, newMangaDir string) error {
	if err := ValidateSegment(sourceDir); err != nil {
		return err
	}
	if err := ValidateSegment(oldMangaDir); err != nil {
		return err
	}
	if err := ValidateSegment(newMangaDir); err != nil {
		return err
	}
	return s.withShare(ctx, func(share *smb2.Share) error {
		oldPath := s.joinPath(sourceDir, oldMangaDir)
		newPath := s.joinPath(sourceDir, newMangaDir)
		if _, err := share.Stat(oldPath); err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return ErrNotFound
			}
			return err
		}
		return share.Rename(oldPath, newPath)
	})
}

func (s *SMBStore) RenameChapter(ctx context.Context, sourceDir, mangaDir, oldChapterDir, newChapterDir string) error {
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
	return s.withShare(ctx, func(share *smb2.Share) error {
		oldPath := s.joinPath(sourceDir, mangaDir, oldBase+".cbz")
		newPath := s.joinPath(sourceDir, mangaDir, newBase+".cbz")
		if _, err := share.Stat(oldPath); err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return ErrNotFound
			}
			return err
		}
		return share.Rename(oldPath, newPath)
	})
}

func (s *SMBStore) WalkChapters(ctx context.Context) ([]ChapterEntry, error) {
	var out []ChapterEntry
	err := s.withShare(ctx, func(share *smb2.Share) error {
		out = out[:0]
		refreshDeadline := func() {
			if s.conn != nil && s.cfg.OpTimeout > 0 {
				_ = s.conn.SetDeadline(time.Now().Add(s.cfg.OpTimeout))
			}
		}

		root := s.joinPath()
		if root != "" {
			if err := share.MkdirAll(root, 0o755); err != nil {
				return err
			}
		}
		refreshDeadline()
		sources, err := share.ReadDir(root)
		if err != nil {
			return err
		}
		for _, srcInfo := range sources {
			if err := ctx.Err(); err != nil {
				return err
			}
			if !srcInfo.IsDir() || strings.HasPrefix(srcInfo.Name(), ".") || srcInfo.Name() == "_sync" {
				continue
			}
			refreshDeadline()
			mangas, err := share.ReadDir(s.joinPath(srcInfo.Name()))
			if err != nil {
				if errors.Is(err, os.ErrNotExist) || errors.Is(err, os.ErrPermission) {
					continue
				}
				return fmt.Errorf("read source dir %q: %w", srcInfo.Name(), err)
			}
			for _, mangaInfo := range mangas {
				if err := ctx.Err(); err != nil {
					return err
				}
				if !mangaInfo.IsDir() || strings.HasPrefix(mangaInfo.Name(), ".") {
					continue
				}
				refreshDeadline()
				chapters, err := share.ReadDir(s.joinPath(srcInfo.Name(), mangaInfo.Name()))
				if err != nil {
					if errors.Is(err, os.ErrNotExist) || errors.Is(err, os.ErrPermission) {
						continue
					}
					return fmt.Errorf("read manga dir %q/%q: %w", srcInfo.Name(), mangaInfo.Name(), err)
				}
				for _, chInfo := range chapters {
					if chInfo.IsDir() || strings.HasPrefix(chInfo.Name(), ".") {
						continue
					}
					name := chInfo.Name()
					if !strings.HasSuffix(strings.ToLower(name), ".cbz") || strings.HasSuffix(name, ".tmp") {
						continue
					}
					out = append(out, ChapterEntry{
						SourceDir:  srcInfo.Name(),
						MangaDir:   mangaInfo.Name(),
						ChapterDir: name[:len(name)-4],
						SizeBytes:  chInfo.Size(),
						ModTime:    chInfo.ModTime().Unix(),
					})
				}
			}
		}
		return nil
	})
	return out, err
}

func (s *SMBStore) PutSyncSnapshot(ctx context.Context, data []byte) error {
	return s.withShare(ctx, func(share *smb2.Share) error {
		historyDir := s.joinPath("_sync", "history")
		if err := share.MkdirAll(historyDir, 0o755); err != nil {
			return fmt.Errorf("mkdir sync dir: %w", err)
		}

		finalPath := s.joinPath("_sync", "library_latest.tachibk")
		tmpPath := finalPath + ".tmp"
		if err := writeSMBBytes(share, tmpPath, data); err != nil {
			return err
		}
		if err := share.Rename(tmpPath, finalPath); err != nil {
			_ = share.Remove(finalPath)
			if err2 := share.Rename(tmpPath, finalPath); err2 != nil {
				_ = share.Remove(tmpPath)
				return fmt.Errorf("rename sync snapshot: %w", err2)
			}
		}

		// Keep up to 5 rolling backups in _sync/history on NAS.
		histPath := s.joinPath("_sync", "history", fmt.Sprintf("library_%s.tachibk", time.Now().UTC().Format("20060102-150405")))
		if err := writeSMBBytes(share, histPath, data); err == nil {
			if entries, err := share.ReadDir(historyDir); err == nil {
				var names []string
				for _, e := range entries {
					if !e.IsDir() && strings.HasSuffix(e.Name(), ".tachibk") {
						names = append(names, e.Name())
					}
				}
				sort.Strings(names)
				for len(names) > 5 {
					_ = share.Remove(s.joinPath("_sync", "history", names[0]))
					names = names[1:]
				}
			}
		}
		return nil
	})
}

func (s *SMBStore) GetSyncSnapshot(ctx context.Context) ([]byte, error) {
	return s.GetSyncFile(ctx, "library_latest.tachibk")
}

func (s *SMBStore) PutSyncFile(ctx context.Context, filename string, data []byte) error {
	if err := ValidateSegment(filename); err != nil {
		return err
	}
	return s.withShare(ctx, func(share *smb2.Share) error {
		syncDir := s.joinPath("_sync")
		if err := share.MkdirAll(syncDir, 0o755); err != nil {
			return fmt.Errorf("mkdir sync dir: %w", err)
		}
		finalPath := s.joinPath("_sync", filename)
		tmpPath := finalPath + ".tmp"
		if err := writeSMBBytes(share, tmpPath, data); err != nil {
			return err
		}
		if err := share.Rename(tmpPath, finalPath); err != nil {
			_ = share.Remove(finalPath)
			if err2 := share.Rename(tmpPath, finalPath); err2 != nil {
				_ = share.Remove(tmpPath)
				return fmt.Errorf("rename sync file %q: %w", filename, err2)
			}
		}
		return nil
	})
}

func (s *SMBStore) GetSyncFile(ctx context.Context, filename string) ([]byte, error) {
	if err := ValidateSegment(filename); err != nil {
		return nil, err
	}
	var data []byte
	err := s.withShare(ctx, func(share *smb2.Share) error {
		f, err := share.Open(s.joinPath("_sync", filename))
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return ErrNotFound
			}
			return err
		}
		defer f.Close()
		b, err := io.ReadAll(f)
		if err != nil {
			return err
		}
		data = b
		return nil
	})
	return data, err
}

func writeSMBBytes(share *smb2.Share, targetPath string, data []byte) error {
	f, err := share.OpenFile(targetPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return err
	}
	_, wErr := f.Write(data)
	cErr := f.Close()
	if wErr != nil {
		_ = share.Remove(targetPath)
		return wErr
	}
	if cErr != nil {
		_ = share.Remove(targetPath)
		return cErr
	}
	return nil
}

func (s *SMBStore) removeDirIfEmpty(share *smb2.Share, dir string) {
	entries, err := share.ReadDir(dir)
	if err != nil || len(entries) > 0 {
		return
	}
	_ = share.Remove(dir)
}

func (s *SMBStore) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.resetLocked()
	return nil
}
