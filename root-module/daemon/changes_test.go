package main

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

func TestEventStreamAndSessionIsolation(t *testing.T) {
	key := strings.Repeat("a", 64)
	s := &activeSync{key: key, status: engineStatus{Session: 12}}
	d := &syncDaemon{queue: t.TempDir(), active: s, changed: make(chan struct{}, 1)}
	client, daemon := net.Pipe()
	defer client.Close()
	done := make(chan struct{})
	go func() { d.serveChanges(daemon); close(done) }()
	client.SetDeadline(time.Now().Add(2 * time.Second))
	check := func() {
		r := readTestResponse(t, client)
		if r.Event != "changed" || r.Profile != nil || r.Engine != nil {
			t.Fatalf("invalid notification: %+v", r)
		}
	}
	check()
	d.update(s, func(v *engineStatus) { v.Connected = true })
	check()
	d.update(s, func(v *engineStatus) { v.Connected = true })
	if len(d.changed) != 0 {
		t.Fatal("identical poll generated a wake")
	}
	req := request{Session: 12, EngineKey: key}
	if r := d.readState(req); r.Engine == nil || !r.Engine.Connected || !r.Engine.Watch {
		t.Fatal("missing snapshot")
	}
	for _, stale := range []request{{Session: 11, EngineKey: key}, {Session: 12, EngineKey: "other"}, {EngineKey: key}} {
		if r := d.readState(stale); r.Engine != nil || r.Event != "configure" {
			t.Fatal("accepted stale session")
		}
	}
	d.active = nil
	if r := d.readState(req); r.Engine != nil || r.Event != "configure" {
		t.Fatal("no reconfiguration after restart")
	}
	client.Close()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("stale subscriber")
	}
}

func TestDaemonSchedulesHistory(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s := &activeSync{}
	d := &syncDaemon{active: s, changed: make(chan struct{}, 1)}
	go d.scheduleHistory(ctx, s, 10*time.Millisecond)
	select {
	case <-d.changed:
	case <-time.After(time.Second):
		t.Fatal("no history wake")
	}
	if d.snapshot(s).HistoryChanged == 0 {
		t.Fatal("missing history generation")
	}
}
