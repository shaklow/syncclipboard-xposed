package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const profileName = "SyncClipboard.json"

func parseHTTPURL(raw string) (*url.URL, error) {
	base, err := url.Parse(raw)
	if err != nil || (base.Scheme != "http" && base.Scheme != "https") || base.Hostname() == "" ||
		base.User != nil || base.RawQuery != "" || base.ForceQuery || base.Fragment != "" {
		return nil, errors.New("Invalid HTTP server URL")
	}
	return base, nil
}

func newBackendRequest(ctx context.Context, target server, method, key string, body io.Reader) (*http.Request, error) {
	if target.Type == "s3" {
		return newS3Request(ctx, target, method, key, body)
	}
	if target.Type != "syncclipboard" && target.Type != "webdav" {
		return nil, errors.New("Unknown clipboard backend")
	}
	base, err := parseHTTPURL(target.URL)
	if err != nil {
		return nil, err
	}
	endpoint := base.String()
	if key != "" {
		if name, file := strings.CutPrefix(key, "file/"); file {
			key = "file/" + url.PathEscape(name)
		}
		endpoint = strings.TrimRight(endpoint, "/") + "/" + key
	}
	req, err := http.NewRequestWithContext(ctx, method, endpoint, body)
	if err != nil {
		return nil, errors.New("Invalid HTTP request")
	}
	setBasicAuth(req, target)
	return req, nil
}

func setBasicAuth(req *http.Request, target server) {
	if target.Username != nil && target.Password != nil {
		req.SetBasicAuth(*target.Username, *target.Password)
	}
}

func transferProfile(ctx context.Context, client *http.Client, req request, fileUploaded bool) response {
	var body io.Reader
	method, key := http.MethodGet, profileName
	switch req.Operation {
	case "get":
	case "test":
		if req.Server.Type == "webdav" {
			method, key = "PROPFIND", ""
		}
		if req.Server.Type == "s3" {
			key = ""
		}
	case "put":
		if !isText(req.Profile) && !(req.Media && fileUploaded && isAttachment(req.Profile)) {
			return response{Error: "Invalid clipboard profile"}
		}
		upload := *req.Profile
		if req.Media && req.Server.Type != "syncclipboard" {
			upload.SyncedAt = time.Now().UTC().Format(time.RFC3339Nano)
		}
		data, err := json.Marshal(upload)
		if err != nil {
			return response{Error: "Invalid clipboard profile"}
		}
		method, body = http.MethodPut, bytes.NewReader(data)
	default:
		return response{Error: "Unknown clipboard operation"}
	}
	httpReq, err := newBackendRequest(ctx, req.Server, method, key, body)
	if err != nil {
		return response{Error: err.Error()}
	}
	if method == http.MethodPut {
		httpReq.Header.Set("Content-Type", "application/json")
	}
	if method == "PROPFIND" {
		httpReq.Header.Set("Depth", "0")
	}
	res, err := client.Do(httpReq)
	if err != nil {
		return response{Error: "Clipboard server is unreachable (" + networkCategory(err) + ")"}
	}
	defer res.Body.Close()
	if method == "PROPFIND" {
		if res.StatusCode != http.StatusMultiStatus {
			return response{Error: fmt.Sprintf("WebDAV server returned HTTP %d", res.StatusCode)}
		}
		return response{}
	}
	if res.StatusCode == http.StatusNotFound && method == http.MethodGet && key == profileName &&
		(req.Server.Type == "webdav" || req.Server.Type == "s3") {
		return response{}
	}
	if !successful(res.StatusCode) {
		return response{Error: fmt.Sprintf("Clipboard server returned HTTP %d", res.StatusCode)}
	}
	if method == http.MethodPut || key == "" {
		return response{}
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, maxFrame+1))
	if err != nil || len(data) > maxFrame {
		return response{Error: "Could not read remote clipboard"}
	}
	var remote *profile
	if json.Unmarshal(data, &remote) != nil || remote == nil || remote.Type == "" {
		return response{Error: "Invalid remote clipboard JSON"}
	}
	media := req.Media && isAttachment(remote) &&
		(req.Extended || remote.Type == "Image" || remote.Type == "File")
	if req.Operation == "test" || (!isText(remote) && !media) {
		return response{}
	}
	return response{Profile: remote}
}

func successful(status int) bool {
	return status >= 200 && status < 300
}

func isText(data *profile) bool {
	return data != nil && data.Type == "Text" && data.Text != nil && !data.HasData &&
		(data.DataName == nil || strings.TrimSpace(*data.DataName) == "")
}

func isAttachment(data *profile) bool {
	return data != nil && (data.Type == "Image" || data.Type == "File" || data.Type == "Group" || data.Type == "Text") && data.HasData &&
		data.Text != nil && data.DataName != nil && validFileName(*data.DataName) &&
		(data.Size == nil || *data.Size >= 0)
}

func validFileName(name string) bool {
	return strings.TrimSpace(name) != "" && name != "." && name != ".." &&
		len(name) <= 255 && !strings.ContainsAny(name, "/\\\x00\r\n")
}
