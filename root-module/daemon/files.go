package main

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"sync"
	"time"
)

const fileChunk = 64 * 1024
const fileTimeout = 2 * time.Minute

func serveFiles(conn net.Conn, client *http.Client) {
	serveFilesWithEngine(conn, client, nil)
}

func serveFilesWithEngine(conn net.Conn, client *http.Client, engine *syncDaemon) {
	for {
		req, err := readRequest(conn)
		if err != nil {
			return
		}
		if !engine.resolve(&req) {
			if writeResponse(conn, response{Error: "Stale server reference"}) != nil {
				return
			}
			continue
		}
		if req.Operation != "cacheImport" && req.Operation != "cacheRead" && req.Operation != "historyDownloadFile" && !validFileName(req.FileName) {
			if writeResponse(conn, response{Error: "Invalid clipboard filename"}) != nil {
				return
			}
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), fileTimeout)
		switch req.Operation {
		case "cacheImport", "cacheRead":
			err = engine.cacheFile(conn, req)
		case "downloadFile", "historyDownloadFile":
			err = downloadFile(ctx, conn, client, req)
		case "uploadFile":
			err = uploadFile(ctx, conn, client, req)
		case "historyUploadFile":
			err = uploadHistoryFile(ctx, conn, client, req)
		case "engineQueueFile":
			err = engine.queueFile(conn, req)
		default:
			err = writeResponse(conn, response{Error: "Unknown file operation"})
		}
		cancel()
		conn.SetReadDeadline(time.Time{})
		if err != nil {
			return
		}
	}
}

func downloadFile(ctx context.Context, conn net.Conn, client *http.Client, req request) error {
	endpoint := "file/" + req.FileName
	if req.Operation == "historyDownloadFile" {
		path, err := historyPath(req.HistoryID)
		if err != nil || req.Server.Type != "syncclipboard" {
			return writeResponse(conn, response{Error: "Invalid history download"})
		}
		endpoint = path + "/data"
	}
	httpReq, err := newBackendRequest(ctx, req.Server, http.MethodGet, endpoint, nil)
	if err != nil {
		return writeResponse(conn, response{Error: err.Error()})
	}
	httpReq.Header.Set("Accept-Encoding", "identity")
	res, err := client.Do(httpReq)
	if err != nil {
		return writeResponse(conn, response{Error: "Clipboard file is unreachable"})
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusNotFound && req.Operation == "historyDownloadFile" {
		return writeResponse(conn, response{Event: "missing"})
	}
	if res.StatusCode != http.StatusOK {
		return writeResponse(conn, response{Error: fmt.Sprintf("File download returned HTTP %d", res.StatusCode)})
	}
	size := res.ContentLength
	if req.MaxSize != nil && (*req.MaxSize < 0 || size > *req.MaxSize) {
		return writeResponse(conn, response{Error: "Clipboard file exceeds the download size limit"})
	}
	hash := res.Header.Get("X-SyncClipboard-Transfer-Data-Hash")
	if err := writeResponse(conn, response{Size: &size, DataHash: hash}); err != nil {
		return err
	}

	buffer := make([]byte, fileChunk)
	var received int64
	result := response{}
	for {
		n, err := res.Body.Read(buffer)
		received += int64(n)
		if req.MaxSize != nil && received > *req.MaxSize {
			result.Error = "Clipboard file exceeds the download size limit"
			break
		}
		if n > 0 {
			conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if err := binary.Write(conn, binary.BigEndian, uint32(n)); err != nil {
				return err
			}
			if _, err := conn.Write(buffer[:n]); err != nil {
				return err
			}
		}
		if err != nil {
			if err != io.EOF || (size >= 0 && received != size) {
				result.Error = "Incomplete clipboard file"
			}
			break
		}
	}
	conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
	if err := binary.Write(conn, binary.BigEndian, uint32(0)); err != nil {
		return err
	}
	return writeResponse(conn, result)
}

func uploadFile(ctx context.Context, conn net.Conn, client *http.Client, req request) error {
	if req.Size == nil || *req.Size < 0 ||
		(req.Profile != nil && (!isAttachment(req.Profile) || *req.Profile.DataName != req.FileName ||
			((req.Profile.Type == "File" || req.Profile.Type == "Image") && req.Profile.Size != nil && *req.Profile.Size != *req.Size))) {
		return writeResponse(conn, response{Error: "Invalid clipboard file metadata"})
	}
	if message := prepareUpload(ctx, client, req.Server); message != "" {
		return writeResponse(conn, response{Error: message})
	}
	source := &fileUploadBody{conn: conn, remaining: *req.Size}
	var body io.Reader = source
	if *req.Size == 0 {
		body = http.NoBody
	}
	httpReq, err := newBackendRequest(ctx, req.Server, http.MethodPut, "file/"+req.FileName, body)
	if err != nil {
		return writeResponse(conn, response{Error: err.Error()})
	}
	httpReq.ContentLength = *req.Size
	httpReq.Header.Set("Content-Type", "application/octet-stream")
	if err := writeResponse(conn, response{}); err != nil {
		return err
	}
	res, err := client.Do(httpReq)
	// An HTTP server can reject a PUT before reading all its bytes. Consume the
	// rest of this IPC upload before sending its error or reading another frame.
	source.Close()
	source.mu.Lock()
	remainder := source.remaining
	source.mu.Unlock()
	if remainder > 0 {
		conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		if _, readErr := io.CopyN(io.Discard, conn, remainder); readErr != nil {
			if res != nil {
				res.Body.Close()
			}
			return readErr
		}
	}
	if err != nil {
		return writeResponse(conn, response{Error: "Clipboard file upload failed"})
	}
	res.Body.Close()
	if !successful(res.StatusCode) {
		return writeResponse(conn, response{Error: fmt.Sprintf("File upload returned HTTP %d", res.StatusCode)})
	}
	if remainder > 0 {
		return writeResponse(conn, response{Error: "Server accepted an incomplete clipboard file"})
	}
	result := response{}
	if req.Profile != nil {
		req.Operation = "put"
		result = transferProfile(ctx, client, req, true)
	}
	return writeResponse(conn, result)
}

func prepareUpload(ctx context.Context, client *http.Client, target server) string {
	if target.Type != "webdav" {
		return ""
	}
	dir, err := newBackendRequest(ctx, target, "MKCOL", "file/", nil)
	if err != nil {
		return err.Error()
	}
	res, err := client.Do(dir)
	if err != nil {
		return "WebDAV file directory is unreachable"
	}
	res.Body.Close()
	if !successful(res.StatusCode) && res.StatusCode != http.StatusMethodNotAllowed {
		return fmt.Sprintf("WebDAV MKCOL returned HTTP %d", res.StatusCode)
	}
	return ""
}

func uploadHistoryFile(ctx context.Context, conn net.Conn, client *http.Client, req request) error {
	if req.Size == nil || *req.Size < 0 || req.Server.Type != "syncclipboard" || !historyID.MatchString(req.HistoryID) {
		return writeResponse(conn, response{Error: "Invalid history attachment"})
	}
	if err := writeResponse(conn, response{}); err != nil {
		return err
	}
	source := &fileUploadBody{conn: conn, remaining: *req.Size}
	result := transferHistory(ctx, client, req, source)
	source.Close()
	if source.remaining != 0 {
		conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		if _, err := io.CopyN(io.Discard, conn, source.remaining); err != nil {
			return err
		}
		if result.Error == "" {
			result = response{Error: "Server accepted an incomplete history attachment"}
		}
	}
	return writeResponse(conn, result)
}

type fileUploadBody struct {
	mu        sync.Mutex
	conn      net.Conn
	remaining int64
	closed    bool
}

func (body *fileUploadBody) Read(buffer []byte) (int, error) {
	body.mu.Lock()
	defer body.mu.Unlock()
	if body.closed {
		return 0, errors.New("file upload is closed")
	}
	if body.remaining == 0 {
		return 0, io.EOF
	}
	if int64(len(buffer)) > body.remaining {
		buffer = buffer[:body.remaining]
	}
	body.conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	n, err := body.conn.Read(buffer)
	body.remaining -= int64(n)
	return n, err
}

func (body *fileUploadBody) Close() error {
	body.mu.Lock()
	body.closed = true
	body.mu.Unlock()
	return nil
}
