package main

import (
	"os"
	"strings"
)

// The app owns the target. The hook can only pause/resume its current revision
// and use an opaque reference for explicit clipboard actions.
func (d *syncDaemon) bind(r request) response {
	d.configMu.Lock()
	defer d.configMu.Unlock()
	if r.Engine == nil || !r.Engine.Native || r.Engine.Revision < d.revision ||
		(r.EngineKey != "local" && !engineKeyPattern.MatchString(r.EngineKey)) || (r.EngineKey == "local" && r.Engine.Enabled) {
		return response{Error: "Invalid app binding"}
	}
	if d.configPath != "" {
		key, err := appKey()
		if err != nil || saveSettings(d.configPath, key, r) != nil {
			// A failed stop must never leave an old session polling.
			os.Remove(d.configPath)
			d.binding = nil
			d.activate(request{Engine: &engineSettings{}})
			return response{Error: "Failed to save module binding"}
		}
	}
	keep := d.binding != nil && d.binding.EngineKey == r.EngineKey && d.revision == r.Engine.Revision
	d.binding = &r
	d.configured = true
	d.revision = r.Engine.Revision
	if !keep || !r.Engine.Policy || !r.Engine.Enabled {
		d.runBound(!r.Engine.Policy)
	}
	wake(d.changed)
	return response{Event: "bound"}
}

// Caller holds configMu. Never mutate the persisted user switch for a temporary device pause.
func (d *syncDaemon) runBound(allowed bool) response {
	r := *d.binding
	settings := *r.Engine
	settings.Enabled = settings.Enabled && allowed
	r.Engine = &settings
	return d.activate(r)
}
func (d *syncDaemon) bridgeState(r request) response {
	d.configMu.Lock()
	defer d.configMu.Unlock()
	if d.binding == nil || r.Engine == nil || r.EngineKey != d.binding.EngineKey || r.Engine.Revision != d.revision {
		return response{Error: "Waiting for current app settings"}
	}
	if d.binding.Operation == "" {
		d.binding.Operation = "appBind"
		if d.configPath != "" {
			if key, err := appKey(); err == nil {
				_ = saveSettings(d.configPath, key, *d.binding)
			}
		}
	}
	reply := d.runBound(r.Engine.Enabled)
	if st := reply.Engine; st != nil {
		for len(st.Events) > 0 && st.Events[0].ID <= r.AfterEvent {
			st.Events = st.Events[1:]
		}
	}
	return reply
}

func (d *syncDaemon) resolve(r *request) bool {
	const prefix = "module://"
	if !strings.HasPrefix(r.Server.URL, prefix) {
		return true
	}
	if d == nil {
		return false
	}
	d.configMu.Lock()
	defer d.configMu.Unlock()
	if d.binding == nil || r.Server.URL != prefix+d.binding.EngineKey || r.Server.Type != d.binding.Server.Type {
		return false
	}
	r.Server = d.binding.Server
	return true
}
