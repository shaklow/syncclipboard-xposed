package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
)

const historyUnavailable = "History server is unreachable"
const historyReadFailure = "Could not read the history response"

var historyID = regexp.MustCompile(`^(Text|Image|File|Group)-([a-fA-F0-9]{64})$`)
var sha256Hex = regexp.MustCompile(`^[a-fA-F0-9]{64}$`)

func historyPath(id string) (string, error) {
	if !historyID.MatchString(id) {
		return "", errors.New("Invalid history profile ID")
	}
	return "api/history/" + id, nil
}

func transferHistory(ctx context.Context, client *http.Client, req request, file io.Reader) response {
	if req.Server.Type != "syncclipboard" {
		return response{Error: "Remote history requires SyncClipboard Server"}
	}
	var method, endpoint, contentType string
	var body io.Reader
	switch req.Operation {
	case "historyQuery":
		method, endpoint = http.MethodPost, "api/history/query"
		if req.Page < 1 || req.Types < 0 || req.Types > 15 {
			return response{Error: "Invalid history filters"}
		}
		values := url.Values{"page": {strconv.Itoa(req.Page)}, "types": {strconv.Itoa(req.Types)}}
		if req.ModifiedAfter != "" {
			values.Set("modifiedAfter", req.ModifiedAfter)
		}
		body, contentType = strings.NewReader(values.Encode()), "application/x-www-form-urlencoded"
	case "historyGet":
		path, err := historyPath(req.HistoryID)
		if err != nil {
			return response{Error: err.Error()}
		}
		method, endpoint = http.MethodGet, path
	case "historyPatch":
		id := historyID.FindStringSubmatch(req.HistoryID)
		if id == nil || !json.Valid(req.Payload) {
			return response{Error: "Invalid history update"}
		}
		method, endpoint = http.MethodPatch, "api/history/"+id[1]+"/"+id[2]
		body, contentType = bytes.NewReader(req.Payload), "application/json"
	case "historyStatistics":
		method, endpoint = http.MethodGet, "api/history/statistics"
	case "historyTime":
		method, endpoint = http.MethodGet, "api/time"
	case "historyPut", "historyUploadFile":
		return uploadHistory(ctx, client, req, file)
	default:
		return response{Error: "Unknown history operation"}
	}
	res, status := historyRequest(ctx, client, req.Server, method, endpoint, body, contentType, "")
	if res.Error != "" {
		return res
	}
	if req.Operation == "historyPatch" && (successful(status) || status == http.StatusConflict) {
		return historyPatchResponse(req, res, status)
	}
	if status == http.StatusNotFound && (req.Operation == "historyGet" || req.Operation == "historyPatch") {
		return response{}
	}
	if !successful(status) {
		return response{Error: fmt.Sprintf("History server returned HTTP %d", status)}
	}
	return res
}

func historyRequest(ctx context.Context, client *http.Client, target server, method, endpoint string, body io.Reader, contentType, dataHash string) (response, int) {
	httpReq, err := newBackendRequest(ctx, target, method, endpoint, body)
	if err != nil {
		return response{Error: err.Error()}, 0
	}
	if contentType != "" {
		httpReq.Header.Set("Content-Type", contentType)
	}
	if dataHash != "" {
		httpReq.Header.Set("X-SyncClipboard-Transfer-Data-Hash", dataHash)
	}
	res, err := client.Do(httpReq)
	if err != nil {
		return response{Error: historyUnavailable}, 0
	}
	defer res.Body.Close()
	if !successful(res.StatusCode) && res.StatusCode != http.StatusConflict {
		return response{}, res.StatusCode
	}
	raw, err := io.ReadAll(io.LimitReader(res.Body, maxFrame+1))
	if err != nil {
		return response{Error: historyReadFailure}, res.StatusCode
	}
	if len(raw) > maxFrame {
		return response{Error: "History response exceeds the IPC limit"}, res.StatusCode
	}
	if len(bytes.TrimSpace(raw)) == 0 {
		return response{}, res.StatusCode
	}
	// Some versions return time as plain text.
	if endpoint == "api/time" && !json.Valid(raw) {
		raw, _ = json.Marshal(strings.TrimSpace(string(raw)))
	}
	if !json.Valid(raw) {
		return response{Error: "Invalid history response"}, res.StatusCode
	}
	return response{Payload: raw}, res.StatusCode
}

func historyPatchResponse(req request, res response, status int) response {
	var fields map[string]json.RawMessage
	data := res.Payload
	if len(data) == 0 {
		if status == http.StatusConflict {
			return response{Error: "Empty history conflict response"}
		}
		data = req.Payload
	}
	if json.Unmarshal(data, &fields) != nil || fields == nil {
		return response{Error: "Invalid history update response"}
	}
	kind, hash, _ := strings.Cut(req.HistoryID, "-")
	fields["type"], _ = json.Marshal(kind)
	fields["hash"], _ = json.Marshal(hash)
	if deleted := fields["isDelete"]; deleted != nil {
		fields["isDeleted"] = deleted
	}
	raw, _ := json.Marshal(fields)
	return response{Payload: raw}
}

func uploadHistory(ctx context.Context, client *http.Client, req request, file io.Reader) response {
	var fields map[string]json.RawMessage
	if !historyID.MatchString(req.HistoryID) || json.Unmarshal(req.Payload, &fields) != nil || fields == nil ||
		(req.DataHash != "" && (file == nil || !sha256Hex.MatchString(req.DataHash))) {
		return response{Error: "Invalid history upload"}
	}
	reader, writer := io.Pipe()
	form := multipart.NewWriter(writer)
	done := make(chan error, 1)
	go func() {
		err := writeHistoryForm(form, fields, req.FileName, file)
		if err == nil {
			err = form.Close()
		}
		writer.CloseWithError(err)
		done <- err
	}()
	result, status := historyRequest(ctx, client, req.Server, http.MethodPost, "api/history", reader, form.FormDataContentType(), req.DataHash)
	reader.Close()
	if result.Error != "" {
		return result
	}
	if !successful(status) && status != http.StatusConflict {
		return response{Error: fmt.Sprintf("History upload returned HTTP %d", status)}
	}
	if err := <-done; err != nil && status != http.StatusConflict {
		return response{Error: "Incomplete history upload"}
	}
	if len(result.Payload) != 0 {
		return result
	}
	req.Operation = "historyGet"
	return transferHistory(ctx, client, req, nil)
}

func writeHistoryForm(form *multipart.Writer, fields map[string]json.RawMessage, name string, file io.Reader) error {
	for key, raw := range fields {
		var value any
		decoder := json.NewDecoder(bytes.NewReader(raw))
		decoder.UseNumber()
		if err := decoder.Decode(&value); err != nil {
			return err
		}
		if value == nil {
			continue
		}
		if err := form.WriteField(key, fmt.Sprint(value)); err != nil {
			return err
		}
	}
	if file != nil {
		part, err := form.CreateFormFile("data", name)
		if err != nil {
			return err
		}
		_, err = io.Copy(part, file)
		return err
	}
	return nil
}
