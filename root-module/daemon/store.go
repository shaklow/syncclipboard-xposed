package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	_ "github.com/mattn/go-sqlite3"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Keep wire names identical to HistoryItem. Android file paths are never accepted.
type item struct {
	ID       string `json:"id"`
	Kind     string `json:"type"`
	Text     string `json:"text"`
	Hash     string `json:"profileHash"`
	Data     bool   `json:"hasData"`
	Name     string `json:"dataName,omitempty"`
	Size     *int64 `json:"size,omitempty"`
	At       int64  `json:"timestamp"`
	Device   string `json:"deviceName,omitempty"`
	Star     bool   `json:"starred"`
	Pin      bool   `json:"pinned"`
	Status   string `json:"syncStatus"`
	Version  int    `json:"version"`
	Modified int64  `json:"lastModified"`
	Accessed int64  `json:"lastAccessed"`
	Deleted  bool   `json:"isDeleted"`
	From     string `json:"from,omitempty"`
}
type library struct {
	db  *sql.DB
	dir string
}

func openLibrary(dir string) (*library, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite3", filepath.Join(dir, "history.db")+"?_busy_timeout=5000&_journal_mode=WAL&_synchronous=FULL&_secure_delete=on")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`CREATE TABLE IF NOT EXISTS entries(owner TEXT NOT NULL,hash TEXT NOT NULL,id TEXT NOT NULL,body TEXT NOT NULL,PRIMARY KEY(owner,hash),UNIQUE(owner,id));
 CREATE TABLE IF NOT EXISTS metadata(owner TEXT NOT NULL, k TEXT NOT NULL, v TEXT NOT NULL, PRIMARY KEY(owner,k));
 CREATE INDEX IF NOT EXISTS visible ON entries(owner,json_extract(body,'$.isDeleted'),json_extract(body,'$.pinned') DESC,json_extract(body,'$.timestamp') DESC);`)
	if err != nil {
		db.Close()
		return nil, err
	}
	return &library{db, dir}, nil
}
func (l *library) meta(key, k string) string {
	var v string
	l.db.QueryRow("SELECT v FROM metadata WHERE owner=? AND k=?", key, k).Scan(&v)
	return v
}
func (l *library) set(key, k, v string) error {
	_, err := l.db.Exec("INSERT OR REPLACE INTO metadata VALUES(?,?,?)", key, k, v)
	return err
}
func (l *library) find(key, id string) (item, error) {
	var raw string
	var v item
	err := l.db.QueryRow("SELECT body FROM entries WHERE owner=? AND id=?", key, id).Scan(&raw)
	if err == nil {
		err = json.Unmarshal([]byte(raw), &v)
	}
	return v, err
}

// Serialize read/modify/write with local edits. Never keep a transaction open across HTTP.
func (l *library) change(key, hash string, fn func(*item) bool) error {
	hash = strings.ToLower(hash)
	if !engineKeyPattern.MatchString(key) || !sha256Hex.MatchString(hash) {
		return errors.New("invalid history key")
	}
	tx, err := l.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var old string
	var v item
	err = tx.QueryRow("SELECT body FROM entries WHERE owner=? AND hash=?", key, hash).Scan(&old)
	if err == nil {
		if err = json.Unmarshal([]byte(old), &v); err != nil {
			return err
		}
	} else if err != sql.ErrNoRows {
		return err
	}
	if !fn(&v) {
		return nil
	}
	v.Hash = hash
	if v.ID == "" {
		v.ID = hash
	}
	if !historyID.MatchString(v.Kind + "-" + hash) {
		return errors.New("invalid history type")
	}
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	if old == string(b) {
		return nil
	}
	_, err = tx.Exec("INSERT INTO entries VALUES(?,?,?,?) ON CONFLICT(owner,hash) DO UPDATE SET body=excluded.body,id=excluded.id", key, hash, v.ID, string(b))
	if err != nil {
		return err
	}
	return tx.Commit()
}
func (l *library) pending(key string) ([]item, error) {
	rows, err := l.db.Query(`SELECT body FROM entries WHERE owner=? AND json_extract(body,'$.syncStatus') IN ('NeedSync','LocalOnly') ORDER BY json_extract(body,'$.isDeleted') DESC`, key)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []item
	for rows.Next() {
		var raw string
		var v item
		if err = rows.Scan(&raw); err != nil {
			return nil, err
		}
		if err = json.Unmarshal([]byte(raw), &v); err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

type localQuery struct {
	Delivery int64  `json:"delivery"`
	Offset   int    `json:"offset"`
	Limit    int    `json:"limit"`
	Search   string `json:"search"`
	Filter   string `json:"filter"`
	Action   string `json:"action"`
	ID       string `json:"id"`
	Hash     string `json:"hash"`
	Items    []item `json:"items"`
	Due      int64  `json:"due"`
}

func output(v any) response { b, _ := json.Marshal(v); return response{Payload: b} }
func (l *library) page(key string, q localQuery) (response, error) {
	where := ` FROM entries WHERE owner=? AND json_extract(body,'$.isDeleted')=0 AND (?='' OR json_extract(body,'$.text') LIKE '%'||?||'%' OR json_extract(body,'$.dataName') LIKE '%'||?||'%') AND (?='' OR (?='starred' AND json_extract(body,'$.starred')=1) OR json_extract(body,'$.type')=?)`
	args := []any{key, q.Search, q.Search, q.Search, q.Filter, q.Filter, q.Filter}
	var count int
	if err := l.db.QueryRow("SELECT count(*)"+where, args...).Scan(&count); err != nil {
		return response{}, err
	}
	rows, err := l.db.Query("SELECT body"+where+` ORDER BY json_extract(body,'$.pinned') DESC,json_extract(body,'$.timestamp') DESC,hash LIMIT ? OFFSET ?`, append(args, min(max(1, q.Limit), 1000), max(q.Offset, 0))...)
	if err != nil {
		return response{}, err
	}
	defer rows.Close()
	data := []json.RawMessage{}
	size := 0
	for rows.Next() {
		var raw string
		if err := rows.Scan(&raw); err != nil {
			return response{}, err
		}
		size += len(raw)
		if size > 700000 && len(data) > 0 {
			break
		}
		data = append(data, json.RawMessage(raw))
	}
	return output(map[string]any{"items": data, "totalCount": count}), rows.Err()
}
func (l *library) edit(key string, q localQuery) error {
	v, err := l.find(key, q.ID)
	if err != nil {
		return err
	}
	return l.change(key, v.Hash, func(r *item) bool {
		if r.ID != v.ID || r.Deleted {
			return false
		}
		switch q.Action {
		case "delete":
			r.Deleted = true
		case "toggleStar":
			r.Star = !r.Star
		case "togglePin":
			r.Pin = !r.Pin
		default:
			return false
		}
		if r.Status != "LocalOnly" || r.Deleted {
			r.Status = "NeedSync"
		}
		r.Modified = max(time.Now().UnixMilli(), r.Modified+1)
		return true
	})
}
func (l *library) capture(key string, p *profile, local bool) error {
	if p == nil || p.Hash == nil || p.Text == nil {
		return errors.New("missing clipboard data")
	}
	return l.change(key, *p.Hash, func(v *item) bool {
		if v.ID != "" && !local {
			return false
		}
		now := time.Now().UnixMilli()
		v.Kind = p.Type
		v.Text = *p.Text
		v.Data = p.HasData
		v.Size = p.Size
		if p.DataName != nil {
			v.Name = *p.DataName
		}
		v.At = now
		v.Accessed = now
		v.Modified = now
		v.Deleted = false
		if v.Status != "NeedSync" || local {
			v.Status = "Synced"
		}
		if local {
			v.Status = "LocalOnly"
		}
		return true
	})
}
