package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

const application = "io.github.erenche.syncclipboard"
const appData = "/data/user_de/0/" + application
const privateKey = "/data/user/0/" + application + "/no_backup/root-engine.key"

// The app creates this key in credential-encrypted, excluded-from-backup storage.
// A locked phone or an uninstalled app cannot resume a saved session.
func appKey() ([]byte, error) {
	info, err := os.Stat(appData)
	if err != nil {
		return nil, err
	}
	uid := info.Sys().(*syscall.Stat_t).Uid
	f, err := os.OpenFile(privateKey, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || uid < 10000 || !st.Mode().IsRegular() || st.Sys().(*syscall.Stat_t).Uid != uid || st.Mode().Perm()&0077 != 0 || st.Size() != 32 {
		return nil, errors.New("invalid application key")
	}
	key := make([]byte, 32)
	_, err = io.ReadFull(f, key)
	return key, err
}
func configCipher(key []byte) (cipher.AEAD, error) {
	block, e := aes.NewCipher(key)
	if e != nil {
		return nil, e
	}
	return cipher.NewGCM(block)
}
func saveSettings(path string, key []byte, r request) error {
	data, e := json.Marshal(request{Operation: r.Operation, Engine: r.Engine, EngineKey: r.EngineKey, Server: r.Server})
	if e != nil {
		return e
	}
	box, e := configCipher(key)
	if e != nil {
		return e
	}
	nonce := make([]byte, box.NonceSize())
	if _, e = rand.Read(nonce); e != nil {
		return e
	}
	data = box.Seal(nonce, nonce, data, []byte(application))
	tmp, e := os.CreateTemp(filepath.Dir(path), ".config-")
	if e != nil {
		return e
	}
	defer os.Remove(tmp.Name())
	if _, e = tmp.Write(data); e == nil {
		e = tmp.Sync()
	}
	closeErr := tmp.Close()
	if e != nil {
		return e
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(tmp.Name(), path)
}
func loadSettings(path string, key []byte) (request, error) {
	var r request
	data, e := os.ReadFile(path)
	if e != nil {
		return r, e
	}
	box, e := configCipher(key)
	if e != nil {
		return r, e
	}
	n := box.NonceSize()
	if len(data) < n {
		return r, errors.New("invalid state")
	}
	raw, e := box.Open(nil, data[:n], data[n:], []byte(application))
	if e != nil {
		return r, e
	}
	e = json.Unmarshal(raw, &r)
	return r, e
}

// Called under configMu. v0.3.0 omitted the operation when sealing settings.
// Keep unmarked bindings compatible with older hooks until bridgeState confirms ownership.
func (d *syncDaemon) restoreSaved(r request) {
	if r.Engine == nil || !r.Engine.Native || (!engineKeyPattern.MatchString(r.EngineKey) && (r.Engine.Enabled || r.EngineKey != "local")) {
		return
	}
	d.revision = r.Engine.Revision
	d.configured = true
	if r.Operation == "appBind" || r.Operation == "" {
		d.binding = &r
		d.runBound(!r.Engine.Policy)
		wake(d.changed)
	} else if r.Engine.Enabled && !r.Engine.Policy {
		d.activate(r)
	}
}

func (d *syncDaemon) restore() {
	for {
		d.configMu.Lock()
		if d.configured {
			d.configMu.Unlock()
			return
		}
		key, err := appKey()
		if err == nil {
			r, e := loadSettings(d.configPath, key)
			if e == nil {
				d.restoreSaved(r)
			}
			d.configMu.Unlock()
			return
		}
		d.configMu.Unlock()
		time.Sleep(5 * time.Second)
	}
}
func (d *syncDaemon) configure(r request) response {
	d.configMu.Lock()
	defer d.configMu.Unlock()
	if r.Engine == nil || (r.Engine.Enabled && !engineKeyPattern.MatchString(r.EngineKey)) {
		return response{Error: "Invalid Root configuration"}
	}
	if r.Engine.Native && r.Engine.Revision < d.revision {
		return response{Error: "Outdated configuration"}
	}
	if d.binding != nil {
		if d.binding.Operation == "appBind" && (r.Operation != "appApply" || r.Engine.Enabled) {
			return response{Error: "App owns this binding"}
		}
		d.binding = nil
	}
	if r.Operation == "appApply" && r.Engine.Enabled && r.Engine.Policy {
		// Device policy is decided by Android. Never resume a paused session from app launch.
		if r.Engine.Revision <= d.revision {
			d.mu.Lock()
			current := d.active
			d.mu.Unlock()
			if current != nil && current.key == r.EngineKey && d.configPath != "" {
				if key, e := appKey(); e == nil {
					saveSettings(d.configPath, key, r)
				}
			}
			return response{}
		}
		r.Engine.Enabled = false
	}
	if d.lib != nil && r.Operation == "engineSync" && r.Engine.Native && r.Engine.Enabled {
		// Seed the receipt exactly once when upgrading from the Android-owned engine.
		if !sha256Hex.MatchString(r.Previous) {
			r.Previous = ""
		}
		if result, err := d.lib.db.Exec("INSERT OR IGNORE INTO metadata VALUES(?,'applied',?)", r.EngineKey, r.Previous); err == nil {
			if n, _ := result.RowsAffected(); n == 1 && r.Previous != "" {
				d.mu.Lock()
				if s := d.active; s != nil && s.key == r.EngineKey && strings.EqualFold(s.status.Ready, r.Previous) {
					s.status.Delivery = 0
				}
				d.mu.Unlock()
			}
		}
		r.Previous = ""
	}
	if r.Engine.Native {
		d.revision = r.Engine.Revision
	}
	d.configured = true
	if d.configPath != "" {
		// Erase the previous target on stop, mode change, or unavailable credentials.
		if !r.Engine.Enabled || !r.Engine.Native {
			os.Remove(d.configPath)
		} else if key, err := appKey(); err == nil {
			if saveSettings(d.configPath, key, r) != nil {
				os.Remove(d.configPath)
			}
		} else {
			os.Remove(d.configPath)
		}
	}
	return d.activate(r)
}
