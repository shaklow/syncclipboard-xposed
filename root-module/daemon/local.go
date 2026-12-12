package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

func (d *syncDaemon) local(r request) response {
	if d.lib == nil || !engineKeyPattern.MatchString(r.EngineKey) {
		return response{Error: "Module storage unavailable"}
	}
	var q localQuery
	if json.Unmarshal(r.Payload, &q) != nil {
		return response{Error: "Invalid local operation"}
	}
	out, err := d.localAction(r.EngineKey, q, r.Profile)
	if err != nil {
		return response{Error: "Local history operation failed"}
	}
	return out
}
func (d *syncDaemon) localAction(key string, q localQuery, p *profile) (response, error) {
	l := d.lib
	d.mu.Lock()
	s := d.active
	d.mu.Unlock()
	if s != nil && s.key != key {
		s = nil
	}
	ok := output(true)
	switch q.Action {
	case "ack":
		// An old bridge callback must never clear a newer clipboard delivery.
		d.mu.Lock()
		defer d.mu.Unlock()
		if s == nil || s != d.active || q.Delivery <= 0 || s.status.Delivery != q.Delivery || !strings.EqualFold(s.status.Ready, q.Hash) {
			return output(false), nil
		}
		if err := l.set(key, "applied", s.status.Ready); err != nil {
			return response{}, err
		}
		s.status.Delivery = 0
		wake(d.changed)
	case "status":
		var st engineStatus
		if s != nil {
			st = d.snapshot(s)
		}
		st.Profile = nil
		st.Ready = ""
		st.UploadedHash = ""
		st.Delivery = 0
		st.Events = nil
		return output(d.report(key, st, 0).Engine), nil
	case "verify":
		for _, v := range q.Items {
			var n int
			if l.db.QueryRow("SELECT count(*) FROM entries WHERE owner=? AND hash=?", key, strings.ToLower(v.Hash)).Scan(&n) != nil || n != 1 {
				return output(false), nil
			}
			if v.Data {
				if _, err := os.Stat(l.asset(key, v.Hash)); err != nil {
					return output(false), nil
				}
			}
		}
		return output(true), nil
	case "probe":
		return output(map[string]any{"imported": l.meta(key, "imported") == "1"}), nil
	case "import":
		for _, v := range q.Items {
			// Migration copies the archive. Only an explicit history refresh or edit
			// may publish old LocalOnly rows that never reached the server.
			if v.Status == "LocalOnly" || v.Status == "" {
				if err := l.set(key, "legacy:"+strings.ToLower(v.Hash), "1"); err != nil {
					return response{}, err
				}
			}
			if err := l.change(key, v.Hash, func(old *item) bool {
				if old.ID != "" && !(old.Status == "Synced" && v.Status == "NeedSync") {
					return false
				}
				if v.Status == "" {
					v.Status = "LocalOnly"
				}
				*old = v
				return true
			}); err != nil {
				return response{}, err
			}
		}
		return ok, nil
	case "commit":
		if err := l.set(key, "imported", "1"); err != nil {
			return response{}, err
		}
		if s != nil {
			wake(s.reconcile)
		}
	case "page":
		return l.page(key, q)
	case "get":
		v, err := l.find(key, q.ID)
		return output(v), err
	case "delete", "toggleStar", "togglePin":
		if err := l.edit(key, q); err != nil {
			return response{}, err
		}
		l.db.Exec("DELETE FROM metadata WHERE owner=? AND k IN (SELECT 'legacy:'||hash FROM entries WHERE owner=? AND id=?)", key, key, q.ID)
		if q.Action == "delete" {
			if v, err := l.find(key, q.ID); err == nil {
				os.Remove(l.asset(key, v.Hash))
			}
		}
		if s != nil {
			wake(s.reconcile)
		}
	case "capture", "published":
		if err := l.capture(key, p, q.Action == "capture"); err != nil {
			return response{}, err
		}
		if q.Due > 0 && p.Hash != nil {
			if err := l.set(key, "expiry:"+*p.Hash, strconv.FormatInt(q.Due, 10)); err != nil {
				return response{}, err
			}
		}
		if q.Action == "published" && p.Hash != nil {
			if err := l.set(key, "applied", *p.Hash); err != nil {
				return response{}, err
			}
		}
		if q.Action == "published" && s != nil {
			d.update(s, func(st *engineStatus) {
				s.published++
				st.Delivery = 0
				st.Profile = p
				st.UploadedAt = time.Now().UnixMilli()
				if p.Hash != nil {
					st.UploadedHash = *p.Hash
				}
			})
		}
	case "sync":
		if s == nil || !s.settings.History || s.target.Type != "syncclipboard" || !d.snapshot(s).Connected {
			return response{}, errors.New("history unavailable")
		}
		if _, err := l.db.Exec("DELETE FROM metadata WHERE owner=? AND k LIKE 'legacy:%'", key); err != nil {
			return response{}, err
		}
		run := d.snapshot(s).HistoryRun
		wake(s.reconcile)
		return output(run), nil
	case "refresh":
		if s != nil {
			wake(s.fetch)
		}
	case "size":
		var total int64
		for _, dir := range []string{l.dir, d.queue} {
			filepath.Walk(dir, func(_ string, info os.FileInfo, err error) error {
				if err == nil && info.Mode().IsRegular() {
					total += info.Size()
				}
				return nil
			})
		}
		return output(total), nil
	case "purge":
		d.configMu.Lock()
		defer d.configMu.Unlock()
		d.activate(request{Engine: &engineSettings{}})
		if d.binding == nil {
			os.Remove(d.configPath)
		}
		d.publisher.Lock()
		defer d.publisher.Unlock()
		d.spool.Lock()
		defer d.spool.Unlock()
		if _, err := l.db.Exec("DELETE FROM entries;DELETE FROM metadata WHERE k!='imported';PRAGMA wal_checkpoint(TRUNCATE)"); err != nil {
			return response{}, err
		}
		if err := os.RemoveAll(filepath.Join(l.dir, "assets")); err != nil {
			return response{}, err
		}
		if err := os.RemoveAll(d.queue); err != nil {
			return response{}, err
		}
	case "clear":
		if _, err := l.db.Exec("DELETE FROM entries WHERE owner=?", key); err != nil {
			return response{}, err
		}
		if _, err := l.db.Exec("DELETE FROM metadata WHERE owner=? AND k NOT IN ('imported','applied')", key); err != nil {
			return response{}, err
		}
		os.RemoveAll(filepath.Join(l.dir, "assets", key))
	case "expire":
		return ok, l.set(key, "expiry:"+q.Hash, strconv.FormatInt(q.Due, 10))
	case "cancelExpiry":
		_, err := l.db.Exec("DELETE FROM metadata WHERE owner=? AND k LIKE 'expiry:%'", key)
		return ok, err
	default:
		return response{}, errors.New("unknown action")
	}
	wake(d.changed)
	return ok, nil
}

func (d *syncDaemon) expire() {
	for range time.Tick(5 * time.Second) {
		rows, err := d.lib.db.Query("SELECT owner,substr(k,8),v FROM metadata WHERE k LIKE 'expiry:%' AND CAST(v AS INTEGER)<=?", time.Now().UnixMilli())
		if err != nil {
			continue
		}
		var tasks [][3]string
		for rows.Next() {
			var a [3]string
			if rows.Scan(&a[0], &a[1], &a[2]) == nil {
				tasks = append(tasks, a)
			}
		}
		rows.Close()
		for _, t := range tasks {
			if d.lib.change(t[0], t[1], func(v *item) bool {
				if v.ID == "" || v.Deleted {
					return false
				}
				v.Deleted = true
				v.Status = "NeedSync"
				v.Modified = time.Now().UnixMilli()
				return true
			}) != nil {
				continue
			}
			d.lib.db.Exec("DELETE FROM metadata WHERE owner=? AND k=? AND v=?", t[0], "expiry:"+t[1], t[2])
			d.mu.Lock()
			if d.active != nil && d.active.key == t[0] {
				wake(d.active.reconcile)
			}
			d.mu.Unlock()
			wake(d.changed)
		}
	}
}
