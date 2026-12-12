package main

import (
	"context"
	"encoding/json"
	"net"
	"strings"
	"testing"
)

func TestDiagnostics(t *testing.T) {
	if networkCategory(&net.DNSError{Name: "secret"}) != "DNS" || networkCategory(context.DeadlineExceeded) != "TIMEOUT" {
		t.Fatal("category")
	}
	d := syncDaemon{queue: t.TempDir()}
	key := strings.Repeat("a", 64)
	text := "private clipboard"
	if err := d.enqueue(request{EngineKey: key, Profile: &profile{Type: "Text", Text: &text}}, nil); err != nil {
		t.Fatal(err)
	}
	s := engineStatus{}
	for i := 0; i < 20; i++ {
		s.event("server", safeFailure("private password HTTP 401"))
	}
	r := d.report(key, s, s.Events[10].ID)
	b, _ := json.Marshal(r)
	if len(s.Events) != 12 || len(r.Engine.Events) != 1 || r.Engine.Pending != 1 || strings.Contains(string(b), "private") || r.Engine.Events[0].Failure != "HTTP 401" {
		t.Fatal("invalid diagnostics")
	}
}
