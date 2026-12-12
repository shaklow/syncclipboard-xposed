package main

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Only fixed operation names, categories and HTTP status codes cross the diagnostics boundary.
type engineEvent struct {
	ID      int64  `json:"id"`
	At      int64  `json:"at"`
	Action  string `json:"action"`
	Failure string `json:"failure,omitempty"`
}

var httpCode = regexp.MustCompile(`HTTP [1-5][0-9]{2}`)

func networkCategory(err error) string {
	var dns *net.DNSError
	var cert *tls.CertificateVerificationError
	var network net.Error
	switch {
	case errors.As(err, &dns):
		return "DNS"
	case errors.As(err, &cert):
		return "TLS"
	case errors.Is(err, context.DeadlineExceeded) || errors.As(err, &network) && network.Timeout():
		return "TIMEOUT"
	case strings.Contains(err.Error(), "tls:"):
		return "TLS"
	default:
		return "NETWORK"
	}
}
func safeFailure(message string) string {
	if message == "" {
		return ""
	}
	if message == historyUnavailable || message == historyReadFailure {
		return "NETWORK"
	}
	if message == context.DeadlineExceeded.Error() {
		return "TIMEOUT"
	}
	if code := httpCode.FindString(message); code != "" {
		return code
	}
	for _, code := range []string{"DNS", "TLS", "TIMEOUT", "NETWORK"} {
		if strings.HasSuffix(message, "("+code+")") {
			return code
		}
	}
	return "REQUEST"
}

func (s *engineStatus) event(action, failure string) {
	now := time.Now()
	id := now.UnixMicro()
	if n := len(s.Events); n > 0 {
		id = max(id, s.Events[n-1].ID+1)
	}
	// Snapshots are marshalled after the engine mutex is released.
	events := append([]engineEvent(nil), s.Events...)
	if len(events) >= 12 {
		events = events[1:]
	}
	s.Events = append(events, engineEvent{id, now.UnixMilli(), action, failure})
}

func (d *syncDaemon) report(key string, s engineStatus, after int64) response {
	s.Version = moduleVersion
	s.Native = d.lib != nil
	if d.lib != nil && engineKeyPattern.MatchString(key) {
		d.lib.db.QueryRow("SELECT count(*) FROM entries WHERE owner=? AND json_extract(body,'$.isDeleted')=1 AND json_extract(body,'$.syncStatus')='NeedSync'", key).Scan(&s.Deletes)
	}
	s.Watch = d.changed != nil
	for len(s.Events) > 0 && s.Events[0].ID <= after {
		s.Events = s.Events[1:]
	}
	if engineKeyPattern.MatchString(key) {
		entries, err := os.ReadDir(filepath.Join(d.queue, key))
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			s.Pending = -1
		}
		for _, e := range entries {
			if e.IsDir() && !strings.HasPrefix(e.Name(), ".") {
				s.Pending++
			}
		}
	}
	return response{Engine: &s}
}
