package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
)

type record struct {
	Hash     string `json:"hash"`
	Kind     string `json:"type"`
	Text     string `json:"text"`
	Created  string `json:"createTime"`
	Modified string `json:"lastModified"`
	Accessed string `json:"lastAccessed"`
	Star     bool   `json:"starred"`
	Pin      bool   `json:"pinned"`
	Data     bool   `json:"hasData"`
	Size     *int64 `json:"size,omitempty"`
	Version  int    `json:"version"`
	Deleted  bool   `json:"isDeleted"`
}

func stamp(at int64) string { return time.UnixMilli(at).UTC().Format(time.RFC3339Nano) }
func millis(s string, fallback int64) int64 {
	t, e := time.Parse(time.RFC3339Nano, s)
	if e != nil {
		return fallback
	}
	return t.UnixMilli()
}
func (l *library) merge(key string, r record) error {
	if !historyID.MatchString(r.Kind + "-" + r.Hash) {
		return errors.New("invalid remote history")
	}
	return l.change(key, r.Hash, func(v *item) bool {
		if v.Status == "NeedSync" {
			// Retain offline edits even when a newer remote version arrives.
			if v.Deleted && r.Deleted {
				v.Status = "Synced"
			}
			v.Version = max(v.Version, r.Version)
			return true
		}
		if v.Version > r.Version || (v.Deleted && !r.Deleted && v.Version >= r.Version) {
			return false
		}
		if v.Status == "LocalOnly" && v.Modified > millis(r.Modified, 0) && !r.Deleted && (v.Star != r.Star || v.Pin != r.Pin) {
			v.Version = r.Version
			v.Status = "NeedSync"
			return true
		}
		if v.Status == "LocalOnly" && r.Deleted && v.Modified > millis(r.Modified, 0) {
			return false
		}
		v.Kind = r.Kind
		v.Text = r.Text
		v.Data = r.Data
		v.Size = r.Size
		v.Star = r.Star
		v.Pin = r.Pin
		v.Deleted = r.Deleted
		v.Status = "Synced"
		v.Version = r.Version
		v.At = millis(r.Created, time.Now().UnixMilli())
		v.Modified = millis(r.Modified, v.At)
		v.Accessed = millis(r.Accessed, v.Modified)
		if v.Data && v.Name == "" {
			switch r.Kind {
			case "Text":
				v.Name = r.Hash + ".txt"
			case "Group":
				v.Name = r.Hash + ".zip"
			default:
				v.Name = r.Text
			}
		}
		return true
	})
}
func (d *syncDaemon) pullHistory(ctx context.Context, s *activeSync) (int, error) {
	l, key := d.lib, s.key
	cursor := l.meta(key, "cursor")
	// Retain the original lower bound when resuming a slow initial import.
	// Only a complete scan advances the incremental cursor.
	type progress struct {
		Page  int
		Start string
	}
	var checkpoint progress
	if cursor == "" {
		json.Unmarshal([]byte(l.meta(key, "initialPull")), &checkpoint)
	}
	if checkpoint.Page < 1 || checkpoint.Page > 1000 || checkpoint.Start == "" {
		start := time.Now()
		if cursor == "" {
			call, cancel := context.WithTimeout(ctx, 8*time.Second)
			serverTime := transferHistory(call, d.client, request{Operation: "historyTime", Server: s.target}, nil)
			cancel()
			var raw string
			if json.Unmarshal(serverTime.Payload, &raw) == nil {
				if t, e := time.Parse(time.RFC3339Nano, raw); e == nil {
					start = t
				}
			}
		}
		checkpoint = progress{1, start.Add(-2 * time.Second).UTC().Format(time.RFC3339Nano)}
	}
	seen := map[string]bool{}
	n := 0
	for page := checkpoint.Page; page <= 1000; page++ {
		var res response
		for attempt := 0; attempt < 3; attempt++ {
			call, cancel := context.WithTimeout(ctx, 30*time.Second)
			res = transferHistory(call, d.client, request{Operation: "historyQuery", Server: s.target, Page: page, ModifiedAfter: cursor, Types: 15}, nil)
			cancel()
			if ctx.Err() != nil {
				return n, ctx.Err()
			}
			if res.Error != historyUnavailable && res.Error != historyReadFailure {
				break
			}
			d.client.CloseIdleConnections()
			if attempt < 2 {
				waitSync(ctx, nil, time.Second<<attempt)
			}
		}
		if res.Error != "" {
			return n, errors.New(res.Error)
		}
		var batch []record
		if json.Unmarshal(res.Payload, &batch) != nil || batch == nil {
			return n, errors.New("invalid history page")
		}
		for _, r := range batch {
			if ctx.Err() != nil {
				return n, ctx.Err()
			}
			id := strings.ToLower(r.Hash)
			if seen[id] {
				continue
			}
			seen[id] = true
			if err := l.merge(key, r); err != nil {
				return n, err
			}
			if !r.Deleted {
				n++
			}
		}
		if len(batch) < 50 {
			if err := l.set(key, "cursor", checkpoint.Start); err != nil {
				return n, err
			}
			if cursor == "" {
				l.db.Exec("DELETE FROM metadata WHERE owner=? AND k='initialPull'", key)
				wake(s.reconcile)
			}
			return n, nil
		}
		if cursor == "" {
			checkpoint.Page = page + 1
			if err := l.set(key, "initialPull", string(output(checkpoint).Payload)); err != nil {
				return n, err
			}
		}
	}
	return n, errors.New("too many history pages")
}

func (d *syncDaemon) pushEdit(ctx context.Context, s *activeSync, v item) error {
	key := s.key
	id := v.Kind + "-" + v.Hash
	version := v.Version
	var reply record
	for attempt := 0; attempt < 2; attempt++ {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if v.Status == "LocalOnly" {
			if v.Deleted {
				return nil
			}
			// Never race the publication of a clipboard profile with a duplicate history POST.
			if d.queued(key, v.Hash) || d.lib.meta(key, "legacy:"+v.Hash) == "1" {
				return nil
			}
			rec := record{Hash: v.Hash, Kind: v.Kind, Text: v.Text, Created: stamp(v.At), Modified: stamp(v.Modified), Accessed: stamp(v.Accessed), Star: v.Star, Pin: v.Pin, Size: v.Size, Data: v.Data, Version: version}
			req := request{Operation: "historyPut", HistoryID: id, Server: s.target, Payload: output(rec).Payload}
			var source *os.File
			if v.Data {
				var err error
				source, err = os.Open(d.lib.asset(key, v.Hash))
				if err != nil {
					return err
				}
				defer source.Close()
				req.FileName = v.Name
				if !validFileName(req.FileName) {
					req.FileName = v.Hash
				}
			}
			res := transferHistory(ctx, d.client, req, sourceReader(source))
			if res.Error != "" {
				return errors.New(res.Error)
			}
			if json.Unmarshal(res.Payload, &reply) != nil {
				return errors.New("invalid history POST response")
			}
			break
		}
		payload := output(map[string]any{"starred": v.Star, "pinned": v.Pin, "isDelete": v.Deleted, "version": version, "lastModified": stamp(v.Modified), "lastAccessed": stamp(v.Accessed)}).Payload
		path := "api/history/" + v.Kind + "/" + v.Hash
		res, status := historyRequest(ctx, d.client, s.target, "PATCH", path, strings.NewReader(string(payload)), "application/json", "")
		if res.Error != "" {
			return errors.New(res.Error)
		}
		if status == 404 {
			return d.lib.change(key, v.Hash, func(x *item) bool {
				if x.Modified != v.Modified {
					return false
				}
				if x.Deleted {
					x.Status = "Synced"
				} else {
					x.Status = "LocalOnly"
				}
				return true
			})
		}
		if !successful(status) && status != 409 {
			return fmt.Errorf("HTTP %d", status)
		}
		reply = record{Version: version, Deleted: v.Deleted, Star: v.Star, Pin: v.Pin}
		if status == 409 {
			reply = record{}
		}
		res = historyPatchResponse(request{HistoryID: id, Payload: payload}, res, status)
		if res.Error != "" || json.Unmarshal(res.Payload, &reply) != nil {
			return errors.New("invalid history PATCH response")
		}
		if status != 409 || (reply.Deleted && v.Deleted) {
			break
		}
		version = reply.Version
		if attempt == 1 {
			if err := d.lib.change(key, v.Hash, func(x *item) bool { x.Version = max(x.Version, version); return x.ID == v.ID }); err != nil {
				return err
			}
			return errors.New("HTTP 409")
		}
	}
	if v.Deleted && !reply.Deleted {
		return errors.New("unconfirmed history deletion")
	}
	return d.lib.change(key, v.Hash, func(x *item) bool {
		if x.ID != v.ID {
			return false
		}
		x.Version = max(x.Version, reply.Version)
		if x.Modified == v.Modified && x.Status == v.Status && x.Deleted == v.Deleted {
			x.Status = "Synced"
		}
		return true
	})
}

func (d *syncDaemon) reconcile(ctx context.Context, s *activeSync) {
	retry := 5 * time.Second
	for ctx.Err() == nil {
		select {
		case <-ctx.Done():
			return
		case <-s.reconcile:
		}
		if !d.snapshot(s).Connected || d.lib.meta(s.key, "imported") != "1" {
			continue
		}
		d.update(s, func(st *engineStatus) { st.Busy = true })
		call, cancel := context.WithTimeout(ctx, 10*time.Minute)
		var n int
		var err error
		if s.settings.History {
			n, err = d.pullHistory(call, s)
		}
		if call.Err() == nil {
			pullErr := err
			var pending []item
			pending, err = d.lib.pending(s.key)
			if pullErr != nil {
				err = pullErr
			}
			for _, v := range pending {
				if (pullErr != nil && !v.Deleted) || (!s.settings.History && !v.Deleted) || (v.Status == "LocalOnly" && !s.settings.Upload) {
					continue
				}
				if call.Err() != nil {
					err = call.Err()
					break
				}
				if e := d.pushEdit(call, s, v); e != nil {
					err = e
				}
			}
		}
		cancel()
		d.update(s, func(st *engineStatus) {
			st.Busy = false
			st.Fetched = n
			st.HistoryRun++
			st.Problem = ""
			if err != nil {
				st.Problem = safeFailure(err.Error())
			} else {
				st.HistoryAt = time.Now().UnixMilli()
			}
			st.event("history", st.Problem)
		})
		if err != nil {
			waitSync(ctx, s.reconcile, retry)
			retry = min(retry*2, 5*time.Minute)
			wake(s.reconcile)
		} else {
			retry = 5 * time.Second
		}
	}
}

func sourceReader(f *os.File) io.Reader {
	if f == nil {
		return nil
	}
	return f
}
