package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func fixture(t *testing.T) *syncDaemon {
	t.Helper()
	dir := t.TempDir()
	l, e := openLibrary(filepath.Join(dir, "engine"))
	if e != nil {
		t.Fatal(e)
	}
	d := &syncDaemon{queue: filepath.Join(dir, "queue"), lib: l, changed: make(chan struct{}, 1), client: http.DefaultClient}
	t.Cleanup(func() { d.configure(request{Engine: &engineSettings{}}); l.db.Close() })
	return d
}
func TestLibraryMigrationAndIsolation(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("a", 64)
	v := item{ID: "42", Kind: "Text", Hash: strings.Repeat("b", 64), Text: "hello", Status: "Synced", At: 12, Version: 4}
	q := localQuery{Action: "import", Items: []item{v}}
	apply := func(q localQuery) {
		t.Helper()
		if _, err := d.localAction(key, q, nil); err != nil {
			t.Fatal(err)
		}
	}
	apply(q)
	apply(localQuery{Action: "toggleStar", ID: "42"})
	apply(q)
	s, err := d.lib.find(key, "42")
	if err != nil || !s.Star || s.Status != "NeedSync" {
		t.Fatal(s, err)
	}
	if _, err = d.lib.find(strings.Repeat("b", 64), "42"); err == nil {
		t.Fatal("leaked between accounts")
	}
	res, err := d.lib.page(key, localQuery{Limit: 10, Search: "he", Filter: "starred"})
	if err != nil || !strings.Contains(string(res.Payload), `"totalCount":1`) {
		t.Fatal(err, string(res.Payload))
	}
	apply(localQuery{Action: "delete", ID: "42"})
	if err = d.lib.merge(key, record{Kind: "Text", Hash: v.Hash, Version: 9}); err != nil {
		t.Fatal(err)
	}
	s, _ = d.lib.find(key, "42")
	if !s.Deleted || s.Status != "NeedSync" || s.Version != 9 {
		t.Fatal("lost tombstone")
	}
	apply(localQuery{Action: "commit"})
	if d.lib.meta(key, "imported") != "1" {
		t.Fatal("missing commit")
	}
	if d.lib.asset("../", v.Hash) != "" || d.lib.asset(key, "../../settings.bin") != "" {
		t.Fatal("unsafe path")
	}
}
func TestHistoryConflictAndConcurrentEdit(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("a", 64)
	v := item{ID: "id", Kind: "Text", Hash: strings.Repeat("c", 64), Status: "NeedSync", Deleted: true, Version: 1}
	d.lib.change(key, v.Hash, func(old *item) bool { *old = v; return true })
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "PATCH" {
			t.Error("expected PATCH")
		}
		if calls.Add(1) == 1 {
			w.WriteHeader(409)
			io.WriteString(w, `{"version":4,"isDelete":false}`)
			return
		}
		var b map[string]any
		json.NewDecoder(r.Body).Decode(&b)
		if b["version"] != float64(4) || b["isDelete"] != true {
			t.Error(b)
		}
		io.WriteString(w, `{"version":5,"isDelete":true}`)
	}))
	defer srv.Close()
	s := &activeSync{key: key, target: server{Type: "syncclipboard", URL: srv.URL}}
	if err := d.pushEdit(context.Background(), s, v); err != nil {
		t.Fatal(err)
	}
	updated, _ := d.lib.find(key, "id")
	if !updated.Deleted || updated.Status != "Synced" || updated.Version != 5 || calls.Load() != 2 {
		t.Fatal(updated)
	}
}
func TestProfileCacheAndRecovery(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("a", 64)
	name, text := "a.png", "photo"
	hash := strings.Repeat("b", 64)
	body := "attachment"
	sum := sha256.Sum256([]byte(body))
	digest := hex.EncodeToString(sum[:])
	p := profile{Type: "Image", Text: &text, DataName: &name, Hash: &hash, HasData: true, TransferDataHash: digest}
	var fetch atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/file/a.png" {
			fetch.Add(1)
			io.WriteString(w, body)
			return
		}
		json.NewEncoder(w).Encode(p)
	}))
	defer srv.Close()
	r := request{EngineKey: key, Engine: &engineSettings{Enabled: true, Native: true, Download: true, Limit: 20, Revision: 3, Interval: 500}, Server: server{Type: "webdav", URL: srv.URL}}
	d.configure(r)
	until := time.Now().Add(3 * time.Second)
	for d.configure(r).Engine.Ready == "" && time.Now().Before(until) {
		time.Sleep(5 * time.Millisecond)
	}
	b, _ := os.ReadFile(d.lib.asset(key, hash))
	if string(b) != body || fetch.Load() != 1 {
		t.Fatal("download did not complete")
	}
	ticket := d.configure(r).Engine.Delivery
	if ticket == 0 {
		t.Fatal("missing delivery")
	}
	for _, id := range []int64{ticket - 1, ticket} {
		_, err := d.localAction(key, localQuery{Action: "ack", Delivery: id, Hash: hash}, nil)
		if err != nil || (d.configure(r).Engine.Delivery == 0) != (id == ticket) {
			t.Fatal("incorrect acknowledgement")
		}
	}
	if d.lib.meta(key, "applied") != hash {
		t.Fatal("receipt missing")
	}
	if d.lib.store(key, hash, strings.NewReader("corrupt"), 20, 7, digest) == nil {
		t.Fatal("bad digest accepted")
	}
	b, _ = os.ReadFile(d.lib.asset(key, hash))
	if string(b) != body {
		t.Fatal("corrupt cache")
	}
	d.configure(request{Engine: &engineSettings{Native: true, Revision: 4}})
	if d.configure(r).Error == "" {
		t.Fatal("stale settings resumed sync")
	}
}
func TestSealedConfig(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config")
	key := make([]byte, 32)
	password := "private password"
	r := request{Server: server{Password: &password}, Engine: &engineSettings{Enabled: true}}
	if err := saveSettings(path, key, r); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(path)
	if strings.Contains(string(b), password) {
		t.Fatal("plaintext secret")
	}
	restored, err := loadSettings(path, key)
	if err != nil || *restored.Server.Password != password {
		t.Fatal("restore failed")
	}
	key[0] = 1
	if _, err := loadSettings(path, key); err == nil {
		t.Fatal("incorrect key accepted")
	}
}
func TestCursorOnlyMovesAfterCompletePull(t *testing.T) {
	var recovered atomic.Bool
	d := fixture(t)
	key := strings.Repeat("a", 64)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/time" {
			json.NewEncoder(w).Encode("2026-01-02T00:00:02Z")
			return
		}
		if r.FormValue("page") == "2" {
			if recovered.Load() {
				io.WriteString(w, "[]")
				return
			}
			w.WriteHeader(503)
			return
		}
		var batch []record
		for i := 0; i < 50; i++ {
			batch = append(batch, record{Kind: "Text", Hash: fmt.Sprintf("%064x", i), Text: "test", Version: 1})
		}
		json.NewEncoder(w).Encode(batch)
	}))
	defer srv.Close()
	s := &activeSync{key: key, target: server{Type: "syncclipboard", URL: srv.URL}}
	n, err := d.pullHistory(context.Background(), s)
	if err == nil || n != 50 || d.lib.meta(key, "cursor") != "" {
		t.Fatal(n, err)
	}

	recovered.Store(true)
	n, err = d.pullHistory(context.Background(), s)
	if err != nil || n != 0 || d.lib.meta(key, "cursor") != "2026-01-02T00:00:00Z" {
		t.Fatal("initial pull did not resume", n, err)
	}
}

func TestQueueOnlyCollapsesConsecutiveCopies(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("a", 64)
	for _, text := range []string{"a", "a", "b", "a"} {
		hash := strings.Repeat(text, 64)
		if err := d.enqueue(request{EngineKey: key, Profile: &profile{Hash: &hash, Type: "Text", Text: &text}}, nil); err != nil {
			t.Fatal(err)
		}
	}
	if d.report(key, engineStatus{}, 0).Engine.Pending != 3 {
		t.Fatal("lost copy or queued duplicate")
	}
}

func TestNativeReceiptAndStatus(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("c", 64)
	text := "fixture"
	hash := fmt.Sprintf("%x", sha256.Sum256([]byte(text)))
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		json.NewEncoder(w).Encode(profile{Type: "Text", Text: &text})
	}))
	defer srv.Close()
	r := request{Operation: "engineSync", EngineKey: key, Previous: hash, Engine: &engineSettings{Native: true, Enabled: true, Download: true, Interval: 1000}, Server: server{Type: "webdav", URL: srv.URL}}
	st := d.configure(r).Engine
	until := time.Now().Add(3 * time.Second)
	for st.Ready == "" && time.Now().Before(until) {
		time.Sleep(5 * time.Millisecond)
		st = d.readState(request{EngineKey: key, Session: st.Session}).Engine
	}
	if st.Ready != hash || st.Delivery != 0 {
		t.Fatal("already applied legacy clipboard should not be pasted again")
	}
	out, e := d.localAction(key, localQuery{Action: "status"}, nil)
	if e != nil || strings.Contains(string(out.Payload), hash) || strings.Contains(string(out.Payload), text) {
		t.Fatal("status exposed clipboard")
	}
	r.Previous = strings.Repeat("a", 64)
	d.configure(r)
	if d.lib.meta(key, "applied") != hash {
		t.Fatal("new configuration replaced receipt")
	}
}

func TestBridgeCannotOverrideApp(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("a", 64)
	target := server{Type: "webdav", URL: "https://example.invalid"}
	r := request{Operation: "appBind", Server: target, EngineKey: key, Engine: &engineSettings{Native: true, Enabled: false, Revision: 9}}
	if d.bind(r).Event != "bound" {
		t.Fatal("bind failed")
	}
	cmd := request{EngineKey: key, Engine: &engineSettings{Enabled: true, Revision: 9}, Server: server{Type: "webdav", URL: "module://" + key}}
	if !d.resolve(&cmd) || cmd.Server != target {
		t.Fatal("unresolved")
	}
	if reply := d.bridgeState(cmd); reply.Engine == nil || reply.Engine.Session != 0 {
		t.Fatal("hook resumed a disabled session")
	}
	cmd.Engine.Revision--
	if d.bridgeState(cmd).Error == "" {
		t.Fatal("stale settings accepted")
	}
	cmd.Server.URL = "module://" + strings.Repeat("b", 64)
	if d.resolve(&cmd) {
		t.Fatal("cross account reference")
	}
}

func TestVerifyChecksAccountAndAsset(t *testing.T) {
	d := fixture(t)
	key := strings.Repeat("e", 64)
	v := item{Hash: strings.Repeat("d", 64), Kind: "File", Data: true, Status: "Synced"}
	verify := func(owner string, expected bool) {
		out, err := d.localAction(owner, localQuery{Action: "verify", Items: []item{v}}, nil)
		if err != nil || string(out.Payload) != fmt.Sprint(expected) {
			t.Fatal("handover verification failed", err)
		}
	}
	verify(key, false)
	if _, err := d.localAction(key, localQuery{Action: "import", Items: []item{v}}, nil); err != nil {
		t.Fatal(err)
	}
	verify(key, false)
	if err := d.lib.store(key, v.Hash, strings.NewReader("data"), 4, 4, ""); err != nil {
		t.Fatal(err)
	}
	verify(key, true)
	verify(strings.Repeat("f", 64), false)
}

func TestRestartRestoresBridgeOwnership(t *testing.T) {
	for _, op := range []string{"", "appBind"} {
		for _, enabled := range []bool{true, false} {
			d := fixture(t)
			path := filepath.Join(t.TempDir(), "settings.bin")
			secret := make([]byte, 32)
			r := request{Operation: op, EngineKey: strings.Repeat("a", 64), Engine: &engineSettings{Native: true, Revision: 20, Policy: true, Enabled: enabled}}
			if err := saveSettings(path, secret, r); err != nil {
				t.Fatal(err)
			}
			saved, err := loadSettings(path, secret)
			if err != nil || saved.Operation != op {
				t.Fatal("lost binding operation")
			}
			d.restoreSaved(saved)
			if d.active != nil {
				t.Fatal("resumed without Android policy")
			}
			cmd := request{EngineKey: r.EngineKey, Engine: &engineSettings{Revision: 19}}
			if d.bridgeState(cmd).Error == "" {
				t.Fatal("stale hook accepted")
			}
			cmd.Engine.Revision = 20
			cmd.Engine.Enabled = !enabled
			st := d.bridgeState(cmd)
			if st.Engine == nil || st.Engine.Session != 0 || d.binding.Operation != "appBind" || d.binding.Engine.Enabled != enabled {
				t.Fatal("wrong restored state")
			}
			if d.configure(request{Operation: "engineSync", Engine: r.Engine, EngineKey: r.EngineKey}).Error == "" {
				t.Fatal("legacy hook replaced app binding")
			}
		}
	}
}
