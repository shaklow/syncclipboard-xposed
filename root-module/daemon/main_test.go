package main

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"sync"
	"testing"
	"time"
)

func TestTextRoundTripAndReconnect(t *testing.T) {
	var mu sync.Mutex
	var remote profile
	serverHTTP := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, password, ok := r.BasicAuth()
		if !ok || user != "test" || password != "pass" || r.URL.Path != "/dav/SyncClipboard.json" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		mu.Lock()
		defer mu.Unlock()
		if r.Method == http.MethodPut {
			if json.NewDecoder(r.Body).Decode(&remote) != nil {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			w.WriteHeader(http.StatusNoContent)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"type":"Text","text":%q,"hasData":false,"syncedAt":"2026-12-09"}`, *remote.Text)
	}))
	defer serverHTTP.Close()

	name := fmt.Sprintf("syncclipboard.root.test.%d", os.Getpid())
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	uid := uint32(os.Getuid())
	if bad, err := connectPeer(name, uid+1); err == nil {
		bad.Close()
		t.Fatal("connected to an unexpected UID")
	}
	bad, err := listener.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	bad.Close()

	connect := func() (*net.UnixConn, <-chan struct{}) {
		t.Helper()
		helper, err := connectPeer(name, uid)
		if err != nil {
			t.Fatal(err)
		}
		done := make(chan struct{})
		go func() {
			defer close(done)
			defer helper.Close()
			serve(helper, serverHTTP.Client())
		}()
		conn, err := listener.AcceptUnix()
		if err != nil {
			t.Fatal(err)
		}
		conn.SetDeadline(time.Now().Add(4 * time.Second))
		t.Cleanup(func() { conn.Close() })
		return conn, done
	}

	user, password, localText := "test", "pass", "hello 世界"
	config := server{Type: "webdav", URL: serverHTTP.URL + "/dav/", Username: &user, Password: &password}
	conn, done := connect()
	if result := send(t, conn, request{Operation: "put", Server: config, Profile: &profile{Type: "Text", Text: &localText}}); result.Error != "" {
		t.Fatal(result.Error)
	}
	mu.Lock()
	if remote.Text == nil || *remote.Text != localText {
		mu.Unlock()
		t.Fatal("local text did not reach the server")
	}
	remoteText := "from desktop"
	remote.Text = &remoteText
	mu.Unlock()
	conn.Close()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("helper did not notice the old connection closing")
	}

	conn, _ = connect()
	result := send(t, conn, request{Operation: "get", Server: config})
	if result.Error != "" || result.Profile == nil || result.Profile.Text == nil || *result.Profile.Text != remoteText {
		t.Fatalf("reconnected helper did not return remote text: %+v", result)
	}
}

func TestWebDAVProbeAndUnsupportedProfiles(t *testing.T) {
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "PROPFIND" && r.Header.Get("Depth") == "0" && r.URL.Path == "/dav/" {
			w.WriteHeader(http.StatusMultiStatus)
			return
		}
		if r.Method != http.MethodGet || r.URL.Path != "/dav/SyncClipboard.json" {
			t.Errorf("unexpected request: %s %s", r.Method, r.URL.Path)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		io.WriteString(w, `{"type":"Text","text":"file placeholder","dataName":"file.jpg","hasData":false}`)
	}))
	defer remote.Close()
	config := server{Type: "webdav", URL: remote.URL + "/dav/"}
	for _, op := range []string{"test", "get"} {
		if result := transfer(remote.Client(), request{Operation: op, Server: config}); result.Error != "" || result.Profile != nil {
			t.Fatalf("%s got %+v", op, result)
		}
	}
	if result := transfer(remote.Client(), request{Operation: "put", Server: config, Profile: &profile{Type: "Image", HasData: true}}); result.Error == "" {
		t.Fatal("uploaded a file through the text API")
	}
}

func send(t *testing.T, conn net.Conn, request request) response {
	t.Helper()
	frame, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	if err := binary.Write(conn, binary.BigEndian, uint32(len(frame))); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write(frame); err != nil {
		t.Fatal(err)
	}
	var length uint32
	if err := binary.Read(conn, binary.BigEndian, &length); err != nil || length == 0 || length > maxFrame {
		t.Fatalf("invalid response frame length %d: %v", length, err)
	}
	data := make([]byte, length)
	if _, err := io.ReadFull(conn, data); err != nil {
		t.Fatal(err)
	}
	var result response
	if err := json.Unmarshal(data, &result); err != nil {
		t.Fatal(err)
	}
	return result
}
