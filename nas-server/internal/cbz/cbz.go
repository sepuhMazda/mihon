package cbz

import (
	"archive/zip"
	"errors"
	"fmt"
	"io"
	"mime"
	"path"
	"sort"
	"strings"
	"unicode"
)

var ErrNoImages = errors.New("cbz archive contains no valid image pages")

type PageInfo struct {
	Index       int    `json:"index"`
	Name        string `json:"name"`
	ContentType string `json:"content_type"`
	Size        uint64 `json:"size"`
}

var allowedImageExts = map[string]string{
	".jpg":  "image/jpeg",
	".jpeg": "image/jpeg",
	".png":  "image/png",
	".webp": "image/webp",
	".gif":  "image/gif",
	".avif": "image/avif",
	".jxl":  "image/jxl",
	".bmp":  "image/bmp",
	".heic": "image/heic",
	".heif": "image/heif",
}

// Inspect validates that the file at archivePath is a readable ZIP containing at least one image page.
func Inspect(archivePath string) ([]PageInfo, error) {
	zr, err := zip.OpenReader(archivePath)
	if err != nil {
		return nil, fmt.Errorf("invalid zip archive: %w", err)
	}
	defer zr.Close()
	return inspectZipReader(&zr.Reader)
}

// InspectReaderAt validates a ZIP directly over any io.ReaderAt (such as an SMB file handle).
func InspectReaderAt(r io.ReaderAt, size int64) ([]PageInfo, error) {
	zr, err := zip.NewReader(r, size)
	if err != nil {
		return nil, fmt.Errorf("invalid zip archive: %w", err)
	}
	return inspectZipReader(zr)
}

func inspectZipReader(zr *zip.Reader) ([]PageInfo, error) {
	pages := extractImageEntries(zr.File)
	if len(pages) == 0 {
		return nil, ErrNoImages
	}

	result := make([]PageInfo, len(pages))
	for i, f := range pages {
		result[i] = PageInfo{
			Index:       i,
			Name:        f.Name,
			ContentType: contentTypeForName(f.Name),
			Size:        f.UncompressedSize64,
		}
	}
	return result, nil
}

// WritePage streams page `index` from the CBZ archive at archivePath into w.
func WritePage(archivePath string, index int, w io.Writer, onHeaders func(contentType string, size uint64)) error {
	zr, err := zip.OpenReader(archivePath)
	if err != nil {
		return fmt.Errorf("open zip: %w", err)
	}
	defer zr.Close()
	return writePageFromReader(&zr.Reader, index, w, onHeaders)
}

// WritePageFromReaderAt streams page `index` directly from an io.ReaderAt (e.g. SMB file for oversized chapters).
func WritePageFromReaderAt(r io.ReaderAt, size int64, index int, w io.Writer, onHeaders func(contentType string, size uint64)) error {
	zr, err := zip.NewReader(r, size)
	if err != nil {
		return fmt.Errorf("open zip: %w", err)
	}
	return writePageFromReader(zr, index, w, onHeaders)
}

func writePageFromReader(zr *zip.Reader, index int, w io.Writer, onHeaders func(contentType string, size uint64)) error {
	pages := extractImageEntries(zr.File)
	if index < 0 || index >= len(pages) {
		return fmt.Errorf("page index %d out of range (0..%d)", index, len(pages)-1)
	}

	target := pages[index]
	rc, err := target.Open()
	if err != nil {
		return fmt.Errorf("open zip entry %q: %w", target.Name, err)
	}
	defer rc.Close()

	if onHeaders != nil {
		onHeaders(contentTypeForName(target.Name), target.UncompressedSize64)
	}
	_, err = io.Copy(w, rc)
	return err
}

func extractImageEntries(files []*zip.File) []*zip.File {
	out := make([]*zip.File, 0, len(files))
	for _, f := range files {
		if f.FileInfo().IsDir() {
			continue
		}
		base := path.Base(strings.ReplaceAll(f.Name, "\\", "/"))
		if base == "" || strings.HasPrefix(base, ".") {
			continue
		}
		if strings.EqualFold(base, "ComicInfo.xml") {
			continue
		}
		ext := strings.ToLower(path.Ext(base))
		if _, ok := allowedImageExts[ext]; !ok {
			continue
		}
		out = append(out, f)
	}
	sort.Slice(out, func(i, j int) bool {
		return naturalLess(out[i].Name, out[j].Name)
	})
	return out
}

func contentTypeForName(name string) string {
	ext := strings.ToLower(path.Ext(name))
	if ct, ok := allowedImageExts[ext]; ok {
		return ct
	}
	if ct := mime.TypeByExtension(ext); ct != "" {
		return ct
	}
	return "application/octet-stream"
}

func naturalLess(a, b string) bool {
	ra, rb := []rune(a), []rune(b)
	ia, ib := 0, 0
	for ia < len(ra) && ib < len(rb) {
		da, db := unicode.IsDigit(ra[ia]), unicode.IsDigit(rb[ib])
		if da && db {
			naStart, nbStart := ia, ib
			for ia < len(ra) && unicode.IsDigit(ra[ia]) {
				ia++
			}
			for ib < len(rb) && unicode.IsDigit(rb[ib]) {
				ib++
			}
			sa := strings.TrimLeft(string(ra[naStart:ia]), "0")
			sb := strings.TrimLeft(string(rb[nbStart:ib]), "0")
			if len(sa) != len(sb) {
				return len(sa) < len(sb)
			}
			if sa != sb {
				return sa < sb
			}
			if (ia - naStart) != (ib - nbStart) {
				return (ia - naStart) < (ib - nbStart)
			}
			continue
		}
		la, lb := unicode.ToLower(ra[ia]), unicode.ToLower(rb[ib])
		if la != lb {
			return la < lb
		}
		ia++
		ib++
	}
	return len(ra) < len(rb)
}
