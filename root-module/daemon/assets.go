package main

import (
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"time"
)

func (l *library) asset(key, hash string) string {
	if !engineKeyPattern.MatchString(key) || !sha256Hex.MatchString(hash) {
		return ""
	}
	return filepath.Join(l.dir, "assets", key, strings.ToLower(hash))
}
func (l *library) store(key, hash string, src io.Reader, limit, size int64, expected string) error {
	path := l.asset(key, hash)
	if path == "" || limit < 0 || size > limit {
		return errors.New("invalid file")
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".incoming-")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	digest := sha256.New()
	n, err := io.Copy(io.MultiWriter(f, digest), io.LimitReader(src, limit+1))
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil || closeErr != nil || n > limit || (size >= 0 && n != size) {
		return errors.New("incomplete attachment")
	}
	if expected != "" && !strings.EqualFold(expected, hex.EncodeToString(digest.Sum(nil))) {
		return errors.New("attachment digest mismatch")
	}
	if err = os.Rename(f.Name(), path); err != nil {
		return err
	}
	return nil
}
func (l *library) trim(key, keep string, capItems int) {
	// Never evict unsent attachments or deletion tombstones.
	dir := filepath.Join(l.dir, "assets", key)
	entries, _ := os.ReadDir(dir)
	var files []os.FileInfo
	for _, e := range entries {
		if info, err := e.Info(); err == nil && sha256Hex.MatchString(e.Name()) {
			files = append(files, info)
		}
	}
	sort.Slice(files, func(i, j int) bool { return files[i].ModTime().After(files[j].ModTime()) })
	var used int64
	for i, f := range files {
		used += f.Size()
		if (i >= 400 || used > 200<<20) && !strings.EqualFold(f.Name(), keep) {
			var pending int
			if l.db.QueryRow("SELECT count(*) FROM entries WHERE owner=? AND hash=? AND json_extract(body,'$.syncStatus')!='Synced'", key, f.Name()).Scan(&pending) == nil && pending == 0 {
				os.Remove(filepath.Join(dir, f.Name()))
			}
		}
	}
	if capItems <= 0 {
		capItems = 1000
	}
	l.db.Exec(`DELETE FROM entries WHERE owner=? AND hash IN (SELECT hash FROM entries WHERE owner=? AND json_extract(body,'$.syncStatus')='Synced' AND json_extract(body,'$.isDeleted')=0 AND json_extract(body,'$.pinned')=0 AND json_extract(body,'$.starred')=0 ORDER BY json_extract(body,'$.timestamp') DESC LIMIT -1 OFFSET ?)`, key, key, capItems)
}
func (d *syncDaemon) download(ctx context.Context, s *activeSync, p *profile) error {
	if !isAttachment(p) || p.Hash == nil {
		return errors.New("missing attachment")
	}
	if _, err := os.Stat(d.lib.asset(s.key, *p.Hash)); err == nil {
		return nil
	}
	call, cancel := context.WithTimeout(ctx, fileTimeout)
	defer cancel()
	req, err := newBackendRequest(call, s.target, "GET", "file/"+*p.DataName, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept-Encoding", "identity")
	res, err := d.client.Do(req)
	if err != nil {
		return errors.New("NETWORK")
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return fmt.Errorf("HTTP %d", res.StatusCode)
	}
	expected := p.TransferDataHash
	if expected == "" {
		expected = res.Header.Get("X-SyncClipboard-Transfer-Data-Hash")
	}
	if p.Type == "Text" {
		expected = *p.Hash
	}
	return d.lib.store(s.key, *p.Hash, res.Body, s.settings.Limit, res.ContentLength, expected)
}
func (d *syncDaemon) receive(ctx context.Context, s *activeSync) {
	retry := time.Second
	for ctx.Err() == nil {
		select {
		case <-ctx.Done():
			return
		case <-s.receive:
		}
		st := d.snapshot(s)
		p := st.Profile
		if !st.Connected || p == nil || p.Hash == nil || !sha256Hex.MatchString(*p.Hash) {
			continue
		}
		hash := *p.Hash
		if strings.EqualFold(st.Ready, hash) {
			continue
		}
		var err error
		if p.HasData && s.settings.Download && (p.Size == nil || *p.Size <= s.settings.Limit) {
			err = d.download(ctx, s, p)
		}
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			d.update(s, func(v *engineStatus) {
				if reflect.DeepEqual(v.Profile, p) {
					v.DownloadError = safeFailure(err.Error())
					v.event("download", v.DownloadError)
				}
			})
			waitSync(ctx, s.receive, retry)
			retry = min(retry*2, time.Minute)
			wake(s.receive)
			continue
		}
		retry = time.Second
		if !reflect.DeepEqual(d.snapshot(s).Profile, p) {
			wake(s.receive)
			continue
		}
		if err = d.lib.capture(s.key, p, false); err != nil {
			continue
		}
		d.lib.trim(s.key, hash, s.settings.MaxItems)
		deliver := s.settings.Download && (!p.HasData || p.Size == nil || *p.Size <= s.settings.Limit) && !d.queued(s.key, hash)
		d.update(s, func(v *engineStatus) {
			if reflect.DeepEqual(v.Profile, p) {
				v.Ready = hash
				if deliver && !strings.EqualFold(d.lib.meta(s.key, "applied"), hash) {
					v.Delivery = time.Now().UnixNano()
				}
				v.DownloadError = ""
			}
		})
	}
}
func (d *syncDaemon) queued(key, hash string) bool { return d.queueContains(key, hash, false) }
func (d *syncDaemon) queueContains(key, hash string, latestOnly bool) bool {
	dir := filepath.Join(d.queue, key)
	entries, _ := os.ReadDir(dir)
	for i := len(entries) - 1; i >= 0; i-- {
		e := entries[i]
		if !e.IsDir() || strings.HasPrefix(e.Name(), ".") {
			continue
		}
		raw, err := os.ReadFile(filepath.Join(dir, e.Name(), "profile"))
		var p profile
		if err == nil && json.Unmarshal(raw, &p) == nil && p.Hash != nil && strings.EqualFold(*p.Hash, hash) {
			return true
		}
		if latestOnly {
			return false
		}
	}
	return false
}
func (d *syncDaemon) cacheFile(conn net.Conn, r request) error {
	if d == nil || d.lib == nil || d.lib.asset(r.EngineKey, r.HistoryID) == "" {
		return writeResponse(conn, response{Error: "invalid cache key"})
	}
	if r.Operation == "cacheImport" {
		if r.Size == nil || *r.Size < 0 || *r.Size > maxQueuedBytes {
			return writeResponse(conn, response{Error: "invalid cache size"})
		}
		if err := writeResponse(conn, response{}); err != nil {
			return err
		}
		conn.SetReadDeadline(time.Now().Add(fileTimeout))
		source := &io.LimitedReader{R: conn, N: *r.Size}
		err := d.lib.store(r.EngineKey, r.HistoryID, source, maxQueuedBytes, *r.Size, r.DataHash)
		if source.N > 0 {
			return io.ErrUnexpectedEOF
		}
		if err != nil {
			return writeResponse(conn, response{Error: "cache import failed"})
		}
		return writeResponse(conn, response{})
	}
	f, err := os.Open(d.lib.asset(r.EngineKey, r.HistoryID))
	if err != nil {
		return writeResponse(conn, response{Event: "missing"})
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	size := info.Size()
	if r.MaxSize != nil && size > *r.MaxSize {
		return writeResponse(conn, response{Error: "File exceeds limit"})
	}
	if err = writeResponse(conn, response{Size: &size}); err != nil {
		return err
	}
	buf := make([]byte, fileChunk)
	for {
		n, e := f.Read(buf)
		conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
		if err = binary.Write(conn, binary.BigEndian, uint32(n)); err != nil {
			return err
		}
		if n == 0 && e == io.EOF {
			break
		}
		if _, err = conn.Write(buf[:n]); err != nil {
			return err
		}
		if e != nil && e != io.EOF {
			return e
		}
	}
	return writeResponse(conn, response{})
}
