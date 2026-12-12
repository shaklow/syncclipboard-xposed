package main

import (
	"context"
	"net"
	"time"
)

// Only an invalidation crosses this lane. Read snapshots on the authenticated
// command lane so a queued event cannot expose the previous account's data.
func (d *syncDaemon) serveChanges(conn net.Conn) {
	defer conn.Close()
	gone := make(chan struct{})
	go func() {
		var b [1]byte
		conn.Read(b[:]) // one-way lane: EOF or unexpected input ends this subscription
		close(gone)
	}()
	heartbeat := time.NewTicker(20 * time.Second)
	defer heartbeat.Stop()
	event := "changed" // resync after hot reload, even if a previous reader took the wake
	for {
		if writeResponse(conn, response{Event: event}) != nil {
			return
		}
		select {
		case <-gone:
			return
		case <-d.changed:
			event = "changed"
		case <-heartbeat.C:
			event = "alive"
		}
	}
}

// A session is a freshness marker, not an authentication token. A restarted
// daemon issues a new session even if it restores the same configuration.
func (d *syncDaemon) readState(req request) response {
	d.mu.Lock()
	current := d.active
	if current == nil || req.Session == 0 || current.status.Session != req.Session || current.key != req.EngineKey {
		d.mu.Unlock()
		return response{Event: "configure"}
	}
	snapshot := current.status
	d.mu.Unlock()
	return d.report(req.EngineKey, snapshot, req.AfterEvent)
}

func (d *syncDaemon) scheduleHistory(ctx context.Context, state *activeSync, period time.Duration) {
	ticker := time.NewTicker(period)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			d.update(state, func(s *engineStatus) { s.HistoryChanged++ })
		}
	}
}
