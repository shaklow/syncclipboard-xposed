package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestRootEngineQueuesWhileBridgeIsAbsentAndStopsOnDisable(t *testing.T) {
	var mu sync.Mutex
	var requests int
	var remote *profile
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		requests++
		if r.URL.Path != "/SyncClipboard.json" {
			http.NotFound(w, r)
			return
		}
		if r.Method == http.MethodPut {
			var next profile
			if json.NewDecoder(r.Body).Decode(&next) != nil {
				http.Error(w, "Invalid profile", http.StatusBadRequest)
				return
			}
			remote = &next
			w.WriteHeader(http.StatusNoContent)
		} else if remote == nil {
			http.NotFound(w, r)
		} else {
			json.NewEncoder(w).Encode(remote)
		}
	}))
	defer srv.Close()

	queue := filepath.Join(t.TempDir(), "queue")
	key := strings.Repeat("a", 64)
	target := server{Type: "webdav", URL: srv.URL}
	first := syncDaemon{client: srv.Client(), queue: queue}
	text, hash := "queued clipboard", strings.Repeat("1", 64)
	if err := first.enqueue(request{
		EngineKey: key, Profile: &profile{Type: "Text", Text: &text, Hash: &hash},
	}, nil); err != nil {
		t.Fatal(err)
	}
	// A replacement daemon reads the on-disk queue. No Android IPC connection is held.
	second := syncDaemon{client: srv.Client(), queue: queue}
	config := request{EngineKey: key, Server: target, Engine: &engineSettings{Enabled: true, Upload: true, Interval: 500}}
	t.Cleanup(func() { second.configure(request{Engine: &engineSettings{}}) })
	if result := second.configure(config); result.Error != "" {
		t.Fatal(result.Error)
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		state := second.configure(config).Engine
		if state != nil && state.Connected && state.Profile != nil && *state.Profile.Text == text {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("queued clipboard did not reach the server after replacement")
		}
		time.Sleep(10 * time.Millisecond)
	}

	second.configure(request{Engine: &engineSettings{}})
	time.Sleep(50 * time.Millisecond)
	mu.Lock()
	before := requests
	mu.Unlock()
	text = "queued while disabled"
	err := second.enqueue(request{EngineKey: key, Profile: &profile{Type: "Text", Text: &text}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(700 * time.Millisecond)
	mu.Lock()
	defer mu.Unlock()
	if requests != before {
		t.Fatal("background traffic continued after disabling the Root engine")
	}
}

func TestHistoryRoundTripAndPatch(t *testing.T) {
	hash := strings.Repeat("a", 64)
	id := "Text-" + hash
	record := fmt.Sprintf(`{"type":"Text","hash":%q,"text":"fixture"}`, hash)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api/history/query" && r.Method == http.MethodPost:
			if err := r.ParseForm(); err != nil || r.Form.Get("page") != "1" || r.Form.Get("types") != "15" {
				t.Error("history query options were lost")
			}
			io.WriteString(w, "["+record+"]")
		case r.URL.Path == "/api/history" && r.Method == http.MethodPost:
			reader, err := r.MultipartReader()
			if err != nil {
				t.Error(err)
				http.Error(w, "Invalid multipart", http.StatusBadRequest)
				return
			}
			fields := map[string]string{}
			for {
				part, err := reader.NextPart()
				if err != nil {
					break
				}
				data, _ := io.ReadAll(part)
				fields[part.FormName()] = string(data)
			}
			if fields["hash"] != hash || fields["data"] != "sample attachment" {
				t.Error("history record or attachment missing from multipart")
			}
			io.WriteString(w, record)
		case r.URL.Path == "/api/history/Text/"+hash && r.Method == http.MethodPatch:
			w.WriteHeader(http.StatusNoContent)
		case r.URL.Path == "/api/history/"+id+"/data":
			w.Header().Set("X-SyncClipboard-Transfer-Data-Hash", hash)
			io.WriteString(w, "history bytes")
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	target := server{Type: "syncclipboard", URL: srv.URL}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if result := transferHistory(ctx, srv.Client(), request{Operation: "historyQuery", Server: target, Page: 1, Types: 15}, nil); result.Error != "" || !strings.HasPrefix(string(result.Payload), "[") {
		t.Fatalf("history query returned %+v", result)
	}
	if result := transferHistory(ctx, srv.Client(), request{
		Operation: "historyUploadFile", Server: target, HistoryID: id, FileName: "test.txt", Payload: json.RawMessage(record),
	}, strings.NewReader("sample attachment")); result.Error != "" {
		t.Fatal(result.Error)
	}
	if result := transferHistory(ctx, srv.Client(), request{
		Operation: "historyPatch", Server: target, HistoryID: id, Payload: json.RawMessage(`{"starred":true,"version":4}`),
	}, nil); result.Error != "" || !strings.Contains(string(result.Payload), `"starred":true`) {
		t.Fatalf("history patch returned %+v", result)
	}
	conn := fileTestConnection(t, srv.Client())
	writeTestRequest(t, conn, request{Operation: "historyDownloadFile", Server: target, HistoryID: id})
	data, result := readTestDownload(t, conn)
	if result.Error != "" || string(data) != "history bytes" {
		t.Fatalf("history download returned %q, %+v", data, result)
	}
}

func TestNewClipboardWakesFailedUpload(t *testing.T) {
	attempt := make(chan struct{}, 4)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPut {
			attempt <- struct{}{}
		}
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer srv.Close()
	d := syncDaemon{client: srv.Client(), queue: t.TempDir()}
	key := strings.Repeat("a", 64)
	text := "first"
	req := request{EngineKey: key, Profile: &profile{Type: "Text", Text: &text}}
	if err := d.enqueue(req, nil); err != nil {
		t.Fatal(err)
	}
	d.configure(request{EngineKey: key, Server: server{Type: "webdav", URL: srv.URL},
		Engine: &engineSettings{Enabled: true, Upload: true, Interval: 60000}})
	defer d.configure(request{Engine: &engineSettings{}})
	select {
	case <-attempt:
	case <-time.After(2 * time.Second):
		t.Fatal("no upload attempt")
	}
	text = "second"
	if err := d.enqueue(req, nil); err != nil {
		t.Fatal(err)
	}
	select {
	case <-attempt:
	case <-time.After(750 * time.Millisecond):
		t.Fatal("new clipboard did not interrupt retry delay")
	}
}

func TestHistoryRetryOnlyReads(t *testing.T) {
	for _, op := range []string{"historyQuery", "historyPatch"} {
		t.Run(op, func(t *testing.T) {
			var calls atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if calls.Add(1) == 1 {
					panic(http.ErrAbortHandler)
				}
				io.WriteString(w, "[]")
			}))
			defer srv.Close()
			got := transfer(srv.Client(), request{Server: server{Type: "syncclipboard", URL: srv.URL}, Operation: op, Page: 1, Types: 15, HistoryID: "Text-" + strings.Repeat("a", 64), Payload: json.RawMessage("{}")})
			if op == "historyQuery" && (calls.Load() != 2 || string(got.Payload) != "[]") {
				t.Fatal("history query did not recover")
			}
			if op == "historyPatch" && (calls.Load() != 1 || got.Error == "") {
				t.Fatal("history mutation was replayed")
			}
		})
	}
}

func TestOfficialHistoryPatchReplies(t *testing.T) {
	hash := strings.Repeat("b", 64)
	for _, status := range []int{http.StatusOK, http.StatusConflict} {
		t.Run(http.StatusText(status), func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != http.MethodPatch || r.URL.Path != "/api/history/Text/"+hash {
					t.Error("unexpected PATCH request")
				}
				w.WriteHeader(status)
				io.WriteString(w, `{"isDelete":true,"starred":false,"pinned":true,"version":5,"tags":[]}`)
			}))
			defer srv.Close()
			reply := transfer(srv.Client(), request{
				Server:    server{Type: "syncclipboard", URL: srv.URL},
				Operation: "historyPatch", HistoryID: "Text-" + hash,
				Payload: json.RawMessage(`{"version":4,"isDelete":true}`),
			})
			var dto struct {
				Hash, Type        string
				IsDeleted, Pinned bool
				Version           int
			}
			if reply.Error != "" || json.Unmarshal(reply.Payload, &dto) != nil ||
				dto.Hash != hash || dto.Type != "Text" || !dto.IsDeleted || !dto.Pinned || dto.Version != 5 {
				t.Fatal("compact PATCH reply lost record identity or update fields")
			}
		})
	}
}
