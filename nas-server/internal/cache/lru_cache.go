package cache

import (
	"container/list"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"

	"golang.org/x/sync/singleflight"
)

type entry struct {
	key  string
	path string
	size int64
}

// ChapterCache is an on-disk LRU cache for CBZ chapters fetched from SMB, deduplicating
// concurrent downloads of the same chapter with singleflight.
type ChapterCache struct {
	dir      string
	maxBytes int64

	mu        sync.Mutex
	usedBytes int64
	order     *list.List // front = most recently used
	items     map[string]*list.Element
	group     singleflight.Group
}

func NewChapterCache(dir string, maxBytes int64) (*ChapterCache, error) {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return nil, fmt.Errorf("create cache dir: %w", err)
	}
	c := &ChapterCache{
		dir:      dir,
		maxBytes: maxBytes,
		order:    list.New(),
		items:    make(map[string]*list.Element),
	}
	c.loadExisting()
	return c, nil
}

func (c *ChapterCache) loadExisting() {
	entries, err := os.ReadDir(c.dir)
	if err != nil {
		return
	}
	type fileRec struct {
		name  string
		size  int64
		mtime int64
	}
	var recs []fileRec
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		name := e.Name()
		if strings.HasSuffix(name, ".tmp") {
			_ = os.Remove(filepath.Join(c.dir, name))
			continue
		}
		if !strings.HasSuffix(name, ".cbz") {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		recs = append(recs, fileRec{
			name:  name,
			size:  info.Size(),
			mtime: info.ModTime().UnixNano(),
		})
	}
	// Oldest first so pushing to front leaves newest at front.
	sort.Slice(recs, func(i, j int) bool { return recs[i].mtime < recs[j].mtime })
	for _, r := range recs {
		key := strings.TrimSuffix(r.name, ".cbz")
		elem := c.order.PushFront(&entry{
			key:  key,
			path: filepath.Join(c.dir, r.name),
			size: r.size,
		})
		c.items[key] = elem
		c.usedBytes += r.size
	}
	c.evictLocked()
}

func KeyFor(sourceDir, mangaDir, chapterDir string) string {
	h := sha256.New()
	h.Write([]byte(sourceDir))
	h.Write([]byte{0})
	h.Write([]byte(mangaDir))
	h.Write([]byte{0})
	h.Write([]byte(strings.TrimSuffix(chapterDir, ".cbz")))
	return hex.EncodeToString(h.Sum(nil))
}

func (c *ChapterCache) GetOrFetch(ctx context.Context, key string, fetch func(ctx context.Context, dst io.Writer) (int64, error)) (string, error) {
	if path, ok := c.touch(key); ok {
		return path, nil
	}

	val, err, _ := c.group.Do(key, func() (any, error) {
		if path, ok := c.touch(key); ok {
			return path, nil
		}

		if err := os.MkdirAll(c.dir, 0o755); err != nil {
			return "", err
		}
		finalPath := filepath.Join(c.dir, key+".cbz")
		tmpFile, err := os.CreateTemp(c.dir, key+"-*.tmp")
		if err != nil {
			return "", err
		}
		tmpPath := tmpFile.Name()

		n, fetchErr := fetch(ctx, tmpFile)
		closeErr := tmpFile.Close()
		if fetchErr != nil {
			_ = os.Remove(tmpPath)
			return "", fetchErr
		}
		if closeErr != nil {
			_ = os.Remove(tmpPath)
			return "", closeErr
		}
		if err := os.Rename(tmpPath, finalPath); err != nil {
			_ = os.Remove(tmpPath)
			return "", err
		}

		c.record(key, finalPath, n)
		return finalPath, nil
	})
	if err != nil {
		return "", err
	}
	return val.(string), nil
}

func (c *ChapterCache) Invalidate(key string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if elem, ok := c.items[key]; ok {
		ent := elem.Value.(*entry)
		c.order.Remove(elem)
		delete(c.items, key)
		c.usedBytes -= ent.size
		_ = os.Remove(ent.path)
	} else {
		_ = os.Remove(filepath.Join(c.dir, key+".cbz"))
	}
}

func (c *ChapterCache) ClearAll() {
	c.mu.Lock()
	defer c.mu.Unlock()
	for k, elem := range c.items {
		ent := elem.Value.(*entry)
		_ = os.Remove(ent.path)
		delete(c.items, k)
	}
	c.order.Init()
	c.usedBytes = 0
}

func (c *ChapterCache) Stats() (usedBytes int64, maxBytes int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.usedBytes, c.maxBytes
}

func (c *ChapterCache) Has(key string) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	_, ok := c.items[key]
	return ok
}

func (c *ChapterCache) touch(key string) (string, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	elem, ok := c.items[key]
	if !ok {
		return "", false
	}
	ent := elem.Value.(*entry)
	if _, err := os.Stat(ent.path); err != nil {
		c.order.Remove(elem)
		delete(c.items, key)
		c.usedBytes -= ent.size
		return "", false
	}
	c.order.MoveToFront(elem)
	return ent.path, true
}

func (c *ChapterCache) record(key, path string, size int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if elem, ok := c.items[key]; ok {
		old := elem.Value.(*entry)
		c.usedBytes -= old.size
		old.size = size
		old.path = path
		c.usedBytes += size
		c.order.MoveToFront(elem)
	} else {
		elem := c.order.PushFront(&entry{key: key, path: path, size: size})
		c.items[key] = elem
		c.usedBytes += size
	}
	c.evictLocked()
}

func (c *ChapterCache) evictLocked() {
	if c.maxBytes <= 0 {
		return
	}
	for c.usedBytes > c.maxBytes && c.order.Len() > 1 {
		oldest := c.order.Back()
		if oldest == nil {
			break
		}
		ent := oldest.Value.(*entry)
		c.order.Remove(oldest)
		delete(c.items, ent.key)
		c.usedBytes -= ent.size
		_ = os.Remove(ent.path)
	}
}
