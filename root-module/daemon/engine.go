package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"strings"
	"sync"
	"time"
)

const maxQueuedBytes = 256 << 20
const maxQueuedItems = 20

var engineKeyPattern = regexp.MustCompile(`^[a-f0-9]{64}$`)

type engineSettings struct {
	Revision int64 `json:"revision"`
	Policy   bool  `json:"policy"`
	Native   bool  `json:"native"`
	Download bool  `json:"download"`
	Limit    int64 `json:"limit"`
	MaxItems int   `json:"maxItems"`
	History  bool  `json:"history"`
	Enabled  bool  `json:"enabled"`
	Upload   bool  `json:"upload"`
	Push     bool  `json:"push"`
	Interval int64 `json:"interval"`
}

type engineStatus struct {
	Delivery       int64         `json:"delivery"`
	Native         bool          `json:"native"`
	Ready          string        `json:"ready,omitempty"`
	DownloadError  string        `json:"downloadError,omitempty"`
	Busy           bool          `json:"busy"`
	HistoryRun     int64         `json:"historyRun"`
	HistoryAt      int64         `json:"historyAt"`
	Fetched        int           `json:"fetched"`
	Problem        string        `json:"problem,omitempty"`
	Deletes        int           `json:"deletes"`
	Session        int64         `json:"session,omitempty"`
	Watch          bool          `json:"watch,omitempty"`
	Version        string        `json:"version"`
	Pending        int           `json:"pending"`
	Failure        string        `json:"failure,omitempty"`
	UploadFailure  string        `json:"uploadFailure,omitempty"`
	UploadedAt     int64         `json:"uploadedAt"`
	UploadedHash   string        `json:"uploadedHash,omitempty"`
	Events         []engineEvent `json:"events,omitempty"`
	Connected      bool          `json:"connected"`
	PushConnected  bool          `json:"pushConnected"`
	Profile        *profile      `json:"profile,omitempty"`
	HistoryChanged uint64        `json:"historyChanged"`
}

type syncDaemon struct {
	binding    *request
	configPath string
	configMu   sync.Mutex
	configured bool
	revision   int64
	lib        *library
	changed    chan struct{}
	client     *http.Client
	queue      string // Private root storage. The queue contains content and server keys, never credentials.
	mu         sync.Mutex
	active     *activeSync
	spool      sync.Mutex
	publisher  sync.Mutex
}

type activeSync struct {
	receive, reconcile chan struct{}
	key                string
	target             server
	settings           engineSettings
	cancel             context.CancelFunc
	fetch              chan struct{}
	upload             chan struct{}
	status             engineStatus
	published          uint64
}

func (d *syncDaemon) activate(req request) response {
	if req.Engine == nil || (req.Engine.Enabled && !engineKeyPattern.MatchString(req.EngineKey)) {
		return response{Error: "Invalid Root sync configuration"}
	}
	d.mu.Lock()
	if current := d.active; current != nil {
		if current.key == req.EngineKey && reflect.DeepEqual(current.target, req.Server) && current.settings == *req.Engine {
			snapshot := current.status
			d.mu.Unlock()
			return d.report(req.EngineKey, snapshot, req.AfterEvent)
		}
		current.cancel()
		d.active = nil
	}
	if !req.Engine.Enabled {
		d.mu.Unlock()
		return d.report(req.EngineKey, engineStatus{}, req.AfterEvent)
	}
	ctx, cancel := context.WithCancel(context.Background())
	state := &activeSync{
		key: req.EngineKey, target: req.Server, settings: *req.Engine, cancel: cancel,
		fetch: make(chan struct{}, 1), upload: make(chan struct{}, 1),
	}
	state.status.Session = time.Now().UnixNano()
	if state.settings.Native && d.lib != nil {
		state.receive = make(chan struct{}, 1)
		go d.receive(ctx, state)
		if state.target.Type == "syncclipboard" {
			state.reconcile = make(chan struct{}, 1)
			go d.reconcile(ctx, state)
		}
	}
	initial := state.status
	d.active = state
	if state.settings.History && state.target.Type == "syncclipboard" {
		go d.scheduleHistory(ctx, state, 15*time.Minute)
	}
	go d.poll(ctx, state)
	if state.settings.Upload {
		go d.flush(ctx, state)
	}
	if state.settings.Push && state.target.Type == "syncclipboard" {
		go d.push(ctx, state)
	}
	d.mu.Unlock()
	return d.report(req.EngineKey, initial, req.AfterEvent)
}

func (d *syncDaemon) snapshot(state *activeSync) engineStatus {
	d.mu.Lock()
	defer d.mu.Unlock()
	return state.status
}

func (d *syncDaemon) update(state *activeSync, update func(*engineStatus)) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.active == state {
		before := state.status
		update(&state.status)
		if state.receive != nil {
			if p := state.status.Profile; isText(p) && (p.Hash == nil || *p.Hash == "") {
				normalized := *p
				hash := fmt.Sprintf("%x", sha256.Sum256([]byte(*p.Text)))
				normalized.Hash = &hash
				state.status.Profile = &normalized
			}
			if !reflect.DeepEqual(before.Profile, state.status.Profile) {
				state.status.Ready = ""
				state.status.Delivery = 0
				state.status.DownloadError = ""
			}
			if state.status.Connected && state.status.Profile != nil && state.status.Ready == "" && (!before.Connected || !reflect.DeepEqual(before.Profile, state.status.Profile)) {
				wake(state.receive)
			}
			if (!before.Connected && state.status.Connected) || before.HistoryChanged != state.status.HistoryChanged {
				wake(state.reconcile)
			}
		}
		if d.changed != nil && !reflect.DeepEqual(before, state.status) {
			wake(d.changed)
		}
	}
}

func wake(ch chan struct{}) {
	select {
	case ch <- struct{}{}:
	default:
	}
}

func waitSync(ctx context.Context, notification <-chan struct{}, delay time.Duration) {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-notification:
	case <-timer.C:
	}
}

func (d *syncDaemon) poll(ctx context.Context, state *activeSync) {
	interval := time.Duration(max(500, min(state.settings.Interval, 60000))) * time.Millisecond
	retry := interval
	for ctx.Err() == nil {
		d.mu.Lock()
		published := state.published
		wasConnected := state.status.Connected
		d.mu.Unlock()
		call, cancel := context.WithTimeout(ctx, 25*time.Second)
		reply := transferProfile(call, d.client, request{Operation: "get", Server: state.target, Media: true, Extended: true}, false)
		cancel()
		d.update(state, func(status *engineStatus) {
			if published != state.published {
				return
			}
			failure := safeFailure(reply.Error)
			if failure != status.Failure || (!status.Connected && failure == "") {
				status.event("server", failure)
			}
			status.Failure = failure
			status.Connected = reply.Error == ""
			if reply.Error == "" {
				status.Profile = reply.Profile
			}
		})
		if reply.Error == "" {
			retry = interval
			if !wasConnected {
				wake(state.upload)
			}
			if d.snapshot(state).PushConnected {
				retry = time.Minute
			}
		} else {
			retry = min(retry*2, time.Minute)
		}
		waitSync(ctx, state.fetch, retry)
	}
}

func (d *syncDaemon) push(ctx context.Context, state *activeSync) {
	retry := 2 * time.Second
	for ctx.Err() == nil {
		connected := false
		pushErr := listenSignalR(ctx, d.client, state.target, func(event string, pushed *profile) error {
			d.update(state, func(status *engineStatus) {
				if pushed != nil {
					// Invalidate any GET that started before this notification.
					state.published++
					status.Profile, status.Connected = pushed, true
					status.Failure = ""
					status.event("push", "")
				}
				if event == "connected" {
					connected, status.PushConnected = true, true
					status.event("signalr", "")
				}
				if event == "history" || event == "connected" {
					status.HistoryChanged++
				}
			})
			if event != "history" && pushed == nil {
				wake(state.fetch)
			}
			return ctx.Err()
		})
		d.update(state, func(status *engineStatus) {
			status.PushConnected = false
			if pushErr != nil && ctx.Err() == nil {
				status.event("signalr", safeFailure(pushErr.Error()))
			}
		})
		wake(state.fetch)
		if connected {
			retry = 2 * time.Second
		}
		waitSync(ctx, nil, retry)
		retry = min(retry*2, time.Minute)
	}
}

func (d *syncDaemon) enqueue(req request, file io.Reader) error {
	if !engineKeyPattern.MatchString(req.EngineKey) ||
		(file == nil && !isText(req.Profile)) ||
		(file != nil && (!isAttachment(req.Profile) || req.Size == nil || *req.Size < 0 || *req.Size > maxQueuedBytes)) {
		return errors.New("Invalid queued clipboard")
	}
	d.spool.Lock()
	defer d.spool.Unlock()
	dir := filepath.Join(d.queue, req.EngineKey)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return errors.New("Could not create the Root upload queue")
	}
	items, err := os.ReadDir(dir)
	if err != nil {
		return errors.New("Could not read the Root upload queue")
	}
	metadata, err := json.Marshal(req.Profile)
	if err != nil {
		return errors.New("Could not save the clipboard profile")
	}
	var used int64
	count := 0
	for _, item := range items {
		if !item.IsDir() || strings.HasPrefix(item.Name(), ".") {
			continue
		}
		count++
		for _, name := range []string{"profile", "data"} {
			if info, err := os.Stat(filepath.Join(dir, item.Name(), name)); err == nil {
				used += info.Size()
			}
		}
	}
	needed := int64(len(metadata))
	if file != nil {
		needed += *req.Size
	}
	if count >= maxQueuedItems || used+needed > maxQueuedBytes {
		return errors.New("Root upload queue is full")
	}
	stage, err := os.MkdirTemp(dir, ".incoming-")
	if err != nil {
		return errors.New("Could not stage the clipboard upload")
	}
	defer os.RemoveAll(stage)
	if file != nil {
		target, err := os.OpenFile(filepath.Join(stage, "data"), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return errors.New("Could not stage the clipboard data")
		}
		_, err = io.CopyN(target, file, *req.Size)
		if closeErr := target.Close(); err != nil || closeErr != nil {
			return errors.New("Incomplete queued clipboard data")
		}
	}
	name := fmt.Sprintf("%020d-%s", time.Now().UnixNano(), strings.TrimPrefix(filepath.Base(stage), ".incoming-"))
	if err := os.WriteFile(filepath.Join(stage, "profile"), metadata, 0600); err != nil {
		return errors.New("Could not stage the clipboard profile")
	}
	if d.lib != nil && req.Profile.Hash != nil && sha256Hex.MatchString(*req.Profile.Hash) {
		if file != nil {
			src, err := os.Open(filepath.Join(stage, "data"))
			if err != nil {
				return err
			}
			err = d.lib.store(req.EngineKey, *req.Profile.Hash, src, maxQueuedBytes, *req.Size, req.Profile.TransferDataHash)
			src.Close()
			if err != nil {
				return err
			}
		}
		if d.queueContains(req.EngineKey, *req.Profile.Hash, true) {
			return nil
		}
	}
	if err := os.Rename(stage, filepath.Join(dir, name)); err != nil {
		return errors.New("Could not commit the clipboard upload")
	}
	if d.lib != nil && req.Profile.Hash != nil && sha256Hex.MatchString(*req.Profile.Hash) {
		d.lib.capture(req.EngineKey, req.Profile, true)
		d.lib.db.Exec("DELETE FROM metadata WHERE owner=? AND k=?", req.EngineKey, "legacy:"+strings.ToLower(*req.Profile.Hash))
	}
	d.mu.Lock()
	if d.active != nil && d.active.key == req.EngineKey {
		wake(d.active.upload)
		wake(d.changed)
	}
	d.mu.Unlock()
	return nil
}

func (d *syncDaemon) queueFile(conn net.Conn, req request) error {
	if d == nil || req.Size == nil || *req.Size < 0 || *req.Size > maxQueuedBytes ||
		!engineKeyPattern.MatchString(req.EngineKey) || !isAttachment(req.Profile) {
		return writeResponse(conn, response{Error: "Invalid queued attachment"})
	}
	if err := writeResponse(conn, response{}); err != nil {
		return err
	}
	conn.SetReadDeadline(time.Now().Add(fileTimeout))
	source := &io.LimitedReader{R: conn, N: *req.Size}
	err := d.enqueue(req, source)
	if source.N > 0 {
		if _, drainErr := io.Copy(io.Discard, source); drainErr != nil {
			return drainErr
		}
	}
	if err != nil {
		return writeResponse(conn, response{Error: err.Error()})
	}
	return writeResponse(conn, response{})
}

func (d *syncDaemon) flush(ctx context.Context, state *activeSync) {
	retry := time.Second
	for ctx.Err() == nil {
		err := d.flushNext(ctx, state)
		switch {
		case errors.Is(err, os.ErrNotExist):
			d.update(state, func(s *engineStatus) { s.UploadFailure = "" })
			retry = time.Second
			waitSync(ctx, state.upload, time.Minute)
		case err != nil:
			d.update(state, func(s *engineStatus) { s.UploadFailure = safeFailure(err.Error()); s.event("upload", s.UploadFailure) })
			waitSync(ctx, state.upload, retry)
			retry = min(retry*2, time.Minute)
		default:
			retry = time.Second
		}
	}
}

func (d *syncDaemon) flushNext(ctx context.Context, state *activeSync) error {
	d.publisher.Lock()
	defer d.publisher.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	d.spool.Lock()
	dir := filepath.Join(d.queue, state.key)
	items, err := os.ReadDir(dir)
	d.spool.Unlock()
	if err != nil {
		return err
	}
	for _, entry := range items {
		if !entry.IsDir() || strings.HasPrefix(entry.Name(), ".") {
			continue
		}
		path := filepath.Join(dir, entry.Name())
		data, err := os.ReadFile(filepath.Join(path, "profile"))
		var p profile
		if err != nil || json.Unmarshal(data, &p) != nil || (!isText(&p) && !isAttachment(&p)) {
			return os.RemoveAll(path)
		}
		if err := d.publish(ctx, state, &p, path); err != nil {
			return err
		}
		if d.lib != nil && p.Hash != nil {
			d.lib.change(state.key, *p.Hash, func(x *item) bool {
				if x.Status != "LocalOnly" {
					return false
				}
				x.Status = "Synced"
				return true
			})
		}
		err = os.RemoveAll(path)
		wake(d.changed)
		return err
	}
	return os.ErrNotExist
}

func (d *syncDaemon) publish(ctx context.Context, state *activeSync, p *profile, dir string) error {
	remote := d.snapshot(state).Profile
	if remote != nil && p.Hash != nil && remote.Hash != nil && p.Type == remote.Type && strings.EqualFold(*p.Hash, *remote.Hash) {
		if d.lib != nil {
			d.lib.set(state.key, "applied", *p.Hash)
			d.update(state, func(st *engineStatus) {
				if strings.EqualFold(st.Ready, *p.Hash) {
					st.Delivery = 0
				}
			})
		}
		return nil
	}
	call, cancel := context.WithTimeout(ctx, fileTimeout)
	defer cancel()
	if p.HasData {
		file, err := os.Open(filepath.Join(dir, "data"))
		if err != nil {
			return err
		}
		defer file.Close()
		info, err := file.Stat()
		if err != nil {
			return err
		}
		if message := prepareUpload(call, d.client, state.target); message != "" {
			return errors.New(message)
		}
		r, err := newBackendRequest(call, state.target, http.MethodPut, "file/"+*p.DataName, file)
		if err != nil {
			return err
		}
		r.ContentLength = info.Size()
		r.Header.Set("Content-Type", "application/octet-stream")
		response, err := d.client.Do(r)
		if err != nil {
			return err
		}
		response.Body.Close()
		if !successful(response.StatusCode) {
			return fmt.Errorf("file upload returned HTTP %d", response.StatusCode)
		}
	}
	reply := transferProfile(call, d.client, request{Operation: "put", Server: state.target, Media: true, Profile: p}, p.HasData)
	if reply.Error != "" {
		return errors.New(reply.Error)
	}
	if d.lib != nil && p.Hash != nil {
		d.lib.set(state.key, "applied", *p.Hash)
	}
	d.update(state, func(status *engineStatus) {
		status.Delivery = 0
		state.published++
		status.Profile, status.Connected = p, true
		status.UploadedAt = time.Now().UnixMilli()
		status.UploadedHash = ""
		if p.Hash != nil {
			status.UploadedHash = *p.Hash
		}
		status.Failure, status.UploadFailure = "", ""
		status.event("upload", "")
	})
	wake(state.fetch)
	return nil
}
