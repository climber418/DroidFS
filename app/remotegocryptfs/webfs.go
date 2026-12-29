package main

import (
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Minimal WebDAV client used by the remote gocryptfs engine. Every ciphertext
// access goes through this type, so swapping the transport (AList WebDAV,
// another WebDAV server, or a test double) requires no change in the engine.

const (
	propfindRequestBody = `<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>`

	webRequestTimeout = 90 * time.Second
	// maxConfigFileSize guards against a hostile or broken gocryptfs.conf.
	maxConfigFileSize = 1 << 20
	// maxLongNameFileSize matches the limit used by gocryptfs itself.
	maxLongNameFileSize = 512
	// maxErrorBodySize limits how much of an error response is logged.
	maxErrorBodySize = 4 << 10
	// rangeIgnoredLogLimit logs the "Range not honoured" warning only once.
	rangeIgnoredLogLimit = 1
)

var errNotFound = errors.New("not found")

// webEntry is one child of a WebDAV directory listing.
type webEntry struct {
	Name    string
	IsDir   bool
	Size    int64
	ModTime time.Time
}

type webFS struct {
	base   string
	user   string
	pass   string
	client *http.Client
	// cache keeps ciphertext chunks on disk so repeated reads of the same file
	// do not cost network traffic. It may be nil or disabled.
	cache *diskCache

	rangeIgnoredOnce sync.Once
}

func newWebFS(baseURL, user, pass string, cache *diskCache) (*webFS, error) {
	trimmed := strings.TrimRight(baseURL, "/")
	parsed, err := url.Parse(trimmed)
	if err != nil {
		return nil, fmt.Errorf("invalid server url %q: %w", baseURL, err)
	}
	if parsed.Scheme != "http" && parsed.Scheme != "https" {
		return nil, fmt.Errorf("unsupported scheme %q in %q", parsed.Scheme, baseURL)
	}
	return &webFS{
		base:   parsed.String(),
		user:   user,
		pass:   pass,
		client: &http.Client{Timeout: webRequestTimeout},
		cache:  cache,
	}, nil
}

func (w *webFS) caching() bool {
	return w.cache != nil && !w.cache.disabled
}

// urlFor converts a slash separated relative path into an absolute URL. Every
// segment is percent-encoded so encrypted names (base64 with trailing '=') and
// long names survive unchanged.
func (w *webFS) urlFor(rel string) string {
	clean := strings.Trim(rel, "/")
	if clean == "" {
		return w.base + "/"
	}
	segments := strings.Split(clean, "/")
	for i, segment := range segments {
		segments[i] = url.PathEscape(segment)
	}
	return w.base + "/" + strings.Join(segments, "/")
}

func (w *webFS) do(method, rel string, body io.Reader, size int64, headers map[string]string) (*http.Response, error) {
	request, err := http.NewRequest(method, w.urlFor(rel), body)
	if err != nil {
		return nil, fmt.Errorf("%s %s: %w", method, rel, err)
	}
	request.SetBasicAuth(w.user, w.pass)
	for name, value := range headers {
		request.Header.Set(name, value)
	}
	if size >= 0 {
		request.ContentLength = size
	}
	response, err := w.client.Do(request)
	if err != nil {
		return nil, fmt.Errorf("%s %s: %w", method, rel, err)
	}
	if response.StatusCode >= 400 {
		log.Printf("webdav: %s %q failed: %s", method, request.URL.String(), response.Status)
	}
	return response, nil
}

type davMultiStatus struct {
	Responses []davResponse `xml:"response"`
}

type davResponse struct {
	Href      string        `xml:"href"`
	Propstats []davPropstat `xml:"propstat"`
}

type davPropstat struct {
	Prop davProp `xml:"prop"`
}

type davProp struct {
	Collection    *davCollection `xml:"resourcetype>collection"`
	ContentLength string         `xml:"getcontentlength"`
	LastModified  string         `xml:"getlastmodified"`
}

type davCollection struct{}

// propfind lists the children of rel when depth is "1" and stats rel itself when
// depth is "0". The returned entries never contain rel itself.
func (w *webFS) propfind(rel, depth string) ([]webEntry, error) {
	response, err := w.do("PROPFIND", rel, strings.NewReader(propfindRequestBody),
		int64(len(propfindRequestBody)), map[string]string{
			"Depth":        depth,
			"Content-Type": "application/xml; charset=utf-8",
		})
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusMultiStatus && response.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodySize))
		return nil, fmt.Errorf("PROPFIND %s: %s: %s", rel, response.Status,
			strings.TrimSpace(string(body)))
	}
	body, err := io.ReadAll(response.Body)
	if err != nil {
		return nil, fmt.Errorf("PROPFIND %s: read body: %w", rel, err)
	}
	var multiStatus davMultiStatus
	if err := xml.Unmarshal(body, &multiStatus); err != nil {
		return nil, fmt.Errorf("PROPFIND %s: invalid multistatus: %w", rel, err)
	}
	// DAV hrefs may be absolute URLs, server-absolute paths or relative
	// references; resolve them against the request URL. A trailing slash on
	// the base makes relative child hrefs resolve inside the collection.
	requestURL := w.urlFor(rel)
	baseURL := requestURL
	if !strings.HasSuffix(baseURL, "/") {
		baseURL += "/"
	}
	selfPath := normalizeDAVPath(urlPath(requestURL))
	entries := make([]webEntry, 0, len(multiStatus.Responses))
	for _, item := range multiStatus.Responses {
		entryPath := resolveDAVHref(item.Href, baseURL)
		if entryPath == "" {
			log.Printf("webdav: skipping unparsable href %q", item.Href)
			continue
		}
		if entryPath == selfPath {
			continue
		}
		var prop davProp
		for _, propstat := range item.Propstats {
			prop = propstat.Prop
			break
		}
		name := path.Base(entryPath)
		if name == "" || name == "." || name == "/" {
			continue
		}
		size := int64(0)
		if prop.ContentLength != "" {
			if parsedSize, err := strconv.ParseInt(prop.ContentLength, 10, 64); err == nil {
				size = parsedSize
			}
		}
		modTime := time.Unix(0, 0)
		if prop.LastModified != "" {
			if parsedTime, err := http.ParseTime(prop.LastModified); err == nil {
				modTime = parsedTime
			}
		}
		entries = append(entries, webEntry{
			Name:    name,
			IsDir:   prop.Collection != nil,
			Size:    size,
			ModTime: modTime,
		})
	}
	return entries, nil
}

// urlPath returns the decoded path of an absolute or relative URL, or "" when it
// cannot be parsed.
func urlPath(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil {
		return ""
	}
	decoded, err := url.PathUnescape(parsed.EscapedPath())
	if err != nil {
		return parsed.Path
	}
	return decoded
}

// normalizeDAVPath canonicalizes a DAV path so "/dav/a/b/" and "/dav/a/b"
// compare equal.
func normalizeDAVPath(raw string) string {
	if raw == "" {
		return ""
	}
	return path.Clean(raw)
}

// resolveDAVHref resolves a response href (absolute URL, server-absolute path
// or relative reference) against the PROPFIND request base URL and returns its
// cleaned, decoded path.
func resolveDAVHref(rawHref, baseURL string) string {
	base, err := url.Parse(baseURL)
	if err != nil {
		return ""
	}
	ref, err := url.Parse(rawHref)
	if err != nil {
		return ""
	}
	resolved := base.ResolveReference(ref)
	decoded, err := url.PathUnescape(resolved.EscapedPath())
	if err != nil {
		decoded = resolved.Path
	}
	return normalizeDAVPath(decoded)
}

// fetchRange reads length bytes at offset from rel without consulting the
// cache. It tolerates servers that ignore the Range header (falls back to
// discarding the first offset bytes).
func (w *webFS) fetchRange(rel string, offset, length int64) ([]byte, error) {
	headers := map[string]string{}
	if length > 0 {
		headers["Range"] = fmt.Sprintf("bytes=%d-%d", offset, offset+length-1)
	} else if offset > 0 {
		headers["Range"] = fmt.Sprintf("bytes=%d-", offset)
	}
	response, err := w.do(http.MethodGet, rel, nil, -1, headers)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	switch response.StatusCode {
	case http.StatusPartialContent:
		return readBody(response.Body, length)
	case http.StatusOK:
		if len(headers) > 0 {
			w.rangeIgnoredOnce.Do(func() {
				log.Printf("webdav: %s ignored the Range header, reads will be slower", w.base)
			})
		}
		if offset > 0 {
			if _, err := io.CopyN(io.Discard, response.Body, offset); err != nil {
				return nil, fmt.Errorf("GET %s: skip %d bytes: %w", rel, offset, err)
			}
		}
		return readBody(response.Body, length)
	case http.StatusNotFound:
		return nil, errNotFound
	default:
		body, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodySize))
		return nil, fmt.Errorf("GET %s: %s: %s", rel, response.Status, strings.TrimSpace(string(body)))
	}
}

func readBody(reader io.Reader, length int64) ([]byte, error) {
	if length > 0 {
		return io.ReadAll(io.LimitReader(reader, length))
	}
	return io.ReadAll(reader)
}

// readCachedRange serves a ciphertext range from the disk cache, fetching only
// the missing chunks. Consecutive misses are coalesced into one ranged GET.
func (w *webFS) readCachedRange(rel string, id cacheIdentity, offset, length int64) ([]byte, error) {
	if length <= 0 {
		return w.fetchRange(rel, offset, length)
	}
	if !w.caching() || !id.known() {
		return w.fetchRange(rel, offset, length)
	}
	end := offset + length
	if end > id.size {
		end = id.size
	}
	if offset >= end {
		return []byte{}, nil
	}
	result := make([]byte, 0, end-offset)
	lock := w.cache.fillLock(rel)
	lastChunk := (end - 1) / cacheChunkSize
	for chunk := offset / cacheChunkSize; chunk <= lastChunk; chunk++ {
		chunkStart := chunk * cacheChunkSize
		chunkEnd := chunkStart + chunkLength(id, chunk)
		if chunkEnd > end {
			chunkEnd = end
		}
		data, ok := w.cache.get(rel, id, chunk)
		if !ok {
			// Only one goroutine fills a given file at a time; re-check once the
			// lock is held because another reader may have filled this chunk.
			lock.Lock()
			data, ok = w.cache.get(rel, id, chunk)
			if !ok {
				// Never fetch far beyond what this call needs: a 16 byte header
				// read must not download several chunks.
				fillEnd := lastChunk + 1
				if fillEnd > chunk+cacheCoalesceChunks {
					fillEnd = chunk + cacheCoalesceChunks
				}
				if total := chunkCount(id); fillEnd > total {
					fillEnd = total
				}
				fetched, err := w.fillChunks(rel, id, chunk, fillEnd)
				if err != nil {
					lock.Unlock()
					return nil, err
				}
				data, ok = w.cache.get(rel, id, chunk)
				if !ok {
					// The budget may be smaller than the fetched window or the
					// disk may be full: serve the bytes we just downloaded.
					want := chunkLength(id, chunk)
					if int64(len(fetched)) < want {
						lock.Unlock()
						return nil, fmt.Errorf("GET %s: chunk %d is incomplete", rel, chunk)
					}
					data, ok = fetched[:want], true
				}
			}
			lock.Unlock()
			if !ok {
				return nil, fmt.Errorf("GET %s: chunk %d could not be read", rel, chunk)
			}
		}
		from := offset - chunkStart
		if from < 0 {
			from = 0
		}
		to := chunkEnd - chunkStart
		if to > int64(len(data)) {
			to = int64(len(data))
		}
		if from < to {
			result = append(result, data[from:to]...)
		}
	}
	return result, nil
}

// fillChunks downloads [first, end) in one ranged GET, stores the chunks that
// arrived completely and returns the downloaded bytes. A short response simply
// leaves the remaining chunks unfilled so the caller can retry.
func (w *webFS) fillChunks(rel string, id cacheIdentity, first, end int64) ([]byte, error) {
	start := first * cacheChunkSize
	stop := end * cacheChunkSize
	if stop > id.size {
		stop = id.size
	}
	data, err := w.fetchRange(rel, start, stop-start)
	if err != nil {
		return nil, err
	}
	for chunk := first; chunk < end; chunk++ {
		want := chunkLength(id, chunk)
		if want <= 0 {
			break
		}
		from := chunk*cacheChunkSize - start
		if from < 0 || from+want > int64(len(data)) {
			break
		}
		w.cache.put(rel, id, chunk, data[from:from+want])
	}
	return data, nil
}

// readAll reads a small file completely (gocryptfs.conf) without caching.
func (w *webFS) readAll(rel string, maxSize int64) ([]byte, error) {
	data, err := w.fetchRange(rel, 0, 0)
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxSize {
		return nil, fmt.Errorf("file %s is larger than %d bytes", rel, maxSize)
	}
	return data, nil
}

// readAllCached reads a small file whose size and modification time are known
// (long name sidecars, for instance) through the chunk cache.
func (w *webFS) readAllCached(rel string, id cacheIdentity, maxSize int64) ([]byte, error) {
	if id.known() {
		if id.size > maxSize {
			return nil, fmt.Errorf("file %s is larger than %d bytes", rel, maxSize)
		}
		return w.readCachedRange(rel, id, 0, id.size)
	}
	return w.readAll(rel, maxSize)
}

func (w *webFS) writeFile(rel string, data []byte) error {
	response, err := w.do(http.MethodPut, rel, strings.NewReader(string(data)),
		int64(len(data)), map[string]string{"Content-Type": "application/octet-stream"})
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode/100 != 2 {
		body, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodySize))
		return fmt.Errorf("PUT %s: %s: %s", rel, response.Status, strings.TrimSpace(string(body)))
	}
	if w.cache != nil {
		w.cache.invalidate(rel)
	}
	return nil
}

func (w *webFS) mkcol(rel string) error {
	response, err := w.do("MKCOL", rel, nil, -1, nil)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode/100 != 2 {
		body, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodySize))
		return fmt.Errorf("MKCOL %s: %s: %s", rel, response.Status, strings.TrimSpace(string(body)))
	}
	if w.cache != nil {
		w.cache.invalidate(rel)
	}
	return nil
}

func (w *webFS) delete(rel string) error {
	response, err := w.do(http.MethodDelete, rel, nil, -1, nil)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode/100 != 2 {
		body, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodySize))
		return fmt.Errorf("DELETE %s: %s: %s", rel, response.Status, strings.TrimSpace(string(body)))
	}
	if w.cache != nil {
		w.cache.invalidate(rel)
	}
	return nil
}

func (w *webFS) move(srcRel, dstRel string) error {
	response, err := w.do("MOVE", srcRel, nil, -1, map[string]string{
		"Destination": w.urlFor(dstRel),
		"Overwrite":   "T",
	})
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode/100 != 2 {
		body, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodySize))
		return fmt.Errorf("MOVE %s -> %s: %s: %s", srcRel, dstRel, response.Status,
			strings.TrimSpace(string(body)))
	}
	if w.cache != nil {
		w.cache.invalidate(srcRel)
		w.cache.invalidate(dstRel)
	}
	return nil
}

// jsonString marshals value and drops the error path: every call site only uses
// plain structs, so a failure would be a programming error.
func jsonString(value any) string {
	data, err := json.Marshal(value)
	if err != nil {
		log.Printf("json marshal failed: %v", err)
		return ""
	}
	return string(data)
}
