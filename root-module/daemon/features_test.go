package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
)

func TestAttachmentRoundTrip(t *testing.T) {
	for _, kind := range []string{"syncclipboard", "webdav", "s3"} {
		for _, media := range []struct{ kind, name string }{
			{"Image", "红色 +~*.png"},
			{"File", "资料 # 测试+1.bin"},
		} {
			t.Run(kind+"/"+media.kind, func(t *testing.T) { testAttachmentRoundTrip(t, kind, media.kind, media.name, false) })
			if kind == "s3" {
				t.Run("virtual-host/"+media.kind, func(t *testing.T) { testAttachmentRoundTrip(t, kind, media.kind, media.name, true) })
			}
		}
	}
}

func testAttachmentRoundTrip(t *testing.T, kind, profileType, name string, virtual bool) {
	payload := bytes.Repeat([]byte("PNG/test"), maxFrame/8+500)
	profilePath, assetPath, bucketPath := "/base/SyncClipboard.json", "/base/file/"+name, ""
	if kind == "s3" {
		profilePath, assetPath, bucketPath = "/base/media-test/desktop/SyncClipboard.json", "/base/media-test/desktop/file/"+name, "/base/media-test"
	}
	if virtual {
		profilePath, assetPath, bucketPath = "/desktop/SyncClipboard.json", "/desktop/file/"+name, "/"
	}
	var lock sync.Mutex
	var published profile
	var object []byte
	folderReady := kind != "webdav"
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		lock.Lock()
		defer lock.Unlock()
		switch kind {
		case "s3":
			if virtual && r.Host != "media-test.cos.example.test" {
				http.Error(w, "PathStyleDomainForbidden", http.StatusForbidden)
				return
			}
			if !strings.HasPrefix(r.Header.Get("Authorization"), "AWS4-HMAC-SHA256 Credential=test/") {
				t.Error("S3 request missed SigV4 authorization")
			}
		default:
			user, password, ok := r.BasicAuth()
			if !ok || user != "test" || password != "secret" {
				t.Error("HTTP request missed credentials")
			}
		}
		switch {
		case r.Method == "MKCOL" && r.URL.Path == "/base/file/":
			folderReady = true
			w.WriteHeader(http.StatusCreated)
		case r.Method == "PROPFIND" && r.URL.Path == "/base" && r.Header.Get("Depth") == "0":
			w.WriteHeader(http.StatusMultiStatus)
		case r.Method == http.MethodGet && r.URL.Path == bucketPath && r.URL.Query().Get("list-type") == "2":
			if r.URL.Query().Get("prefix") != "desktop" {
				t.Error("S3 test did not use configured prefix")
			}
		case r.Method == http.MethodPut && r.URL.Path == assetPath && folderReady:
			var err error
			object, err = io.ReadAll(r.Body)
			if err != nil {
				t.Error(err)
			}
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodPut && r.URL.Path == profilePath:
			if !bytes.Equal(object, payload) {
				t.Error("profile published before its attachment")
			}
			if err := json.NewDecoder(r.Body).Decode(&published); err != nil {
				t.Error(err)
			}
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodGet && r.URL.Path == profilePath:
			json.NewEncoder(w).Encode(published)
		case r.Method == http.MethodGet && r.URL.Path == assetPath:
			// Send a chunked reply, as a WebDAV proxy may omit Content-Length.
			w.(http.Flusher).Flush()
			w.Write(object)
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL)
			http.NotFound(w, r)
		}
	}))
	defer remote.Close()

	user, secret, preview, hash := "test", "secret", "preview", "media-hash"
	target := server{Type: kind, URL: remote.URL + "/base", Username: &user, Password: &secret, Bucket: "media-test", Prefix: "/desktop/"}
	if virtual {
		target.URL = "http://cos.example.test"
		// Route the signed request to the local fixture without rewriting its Host header.
		remote.Client().Transport = &http.Transport{DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, network, remote.Listener.Addr().String())
		}}
		defer remote.Client().CloseIdleConnections()
		target.PathStyle = true
		if result := transfer(remote.Client(), request{Operation: "get", Server: target}); !strings.Contains(result.Error, "HTTP 403") {
			t.Fatalf("expected path style rejection, got %q", result.Error)
		}
		target.PathStyle = false
	}
	size := int64(len(payload))
	dto := profile{Type: profileType, Text: &preview, Hash: &hash, HasData: true, Size: &size, DataName: &name}
	conn := fileTestConnection(t, remote.Client())
	writeTestRequest(t, conn, request{Operation: "uploadFile", Server: target, Profile: &dto, Media: true, Size: &size, FileName: name})
	if initial := readTestResponse(t, conn); initial.Error != "" {
		t.Fatal(initial.Error)
	}
	if _, err := conn.Write(payload); err != nil {
		t.Fatal(err)
	}
	if result := readTestResponse(t, conn); result.Error != "" {
		t.Fatal(result.Error)
	}
	if result := transfer(remote.Client(), request{Operation: "test", Server: target}); result.Error != "" {
		t.Fatal(result.Error)
	}
	if result := transfer(remote.Client(), request{Operation: "get", Server: target, Media: true}); result.Profile == nil ||
		result.Profile.Type != profileType || result.Profile.DataName == nil || *result.Profile.DataName != name {
		t.Fatalf("unexpected media profile: %+v", result)
	}
	if result := transfer(remote.Client(), request{Operation: "get", Server: target}); result.Profile != nil {
		t.Fatal("returned media to a legacy APK")
	}

	limit := size - 1
	writeTestRequest(t, conn, request{Operation: "downloadFile", Server: target, FileName: name, MaxSize: &limit})
	got, result := readTestDownload(t, conn)
	if result.Error == "" || int64(len(got)) > limit {
		t.Fatalf("exceeded download limit: %d bytes, %+v", len(got), result)
	}
	writeTestRequest(t, conn, request{Operation: "downloadFile", Server: target, FileName: name, MaxSize: &size})
	got, result = readTestDownload(t, conn)
	if result.Error != "" || !bytes.Equal(got, payload) {
		t.Fatalf("invalid download: %d bytes, %+v", len(got), result)
	}
}

func TestFailedFileUploadDoesNotPublishProfile(t *testing.T) {
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/file/clip.bin" {
			t.Error("profile was published for a failed file upload")
		}
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer remote.Close()
	conn := fileTestConnection(t, remote.Client())
	name, preview := "clip.bin", ""
	payload := bytes.Repeat([]byte{3}, 3*maxFrame)
	size := int64(len(payload))
	target := server{Type: "syncclipboard", URL: remote.URL}
	writeTestRequest(t, conn, request{
		Operation: "uploadFile", Server: target, FileName: name, Size: &size, Media: true,
		Profile: &profile{Type: "File", HasData: true, Text: &preview, DataName: &name, Size: &size},
	})
	if reply := readTestResponse(t, conn); reply.Error != "" {
		t.Fatal(reply.Error)
	}
	if _, err := conn.Write(payload); err != nil {
		t.Fatal(err)
	}
	if reply := readTestResponse(t, conn); reply.Error == "" {
		t.Fatal("failed upload reported success")
	}
	writeTestRequest(t, conn, request{Operation: "downloadFile", Server: target, FileName: "../clip.bin"})
	if reply := readTestResponse(t, conn); reply.Error != "Invalid clipboard filename" {
		t.Fatalf("unexpected result after recovering the IPC stream: %+v", reply)
	}
}

func TestSignalRPushAndCancellation(t *testing.T) {
	hubClosed := make(chan struct{})
	remote := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, password, authenticated := r.BasicAuth()
		if !authenticated || user != "test" || password != "secret" {
			t.Error("missing SignalR credentials")
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if r.URL.Path == "/proxy/SyncClipboardHub/negotiate" && r.Method == http.MethodPost &&
			r.URL.Query().Get("negotiateVersion") == "1" {
			io.WriteString(w, `{"connectionId":"id","connectionToken":"a+b/-="}`)
			return
		}
		if r.URL.Path != "/proxy/SyncClipboardHub" || r.URL.Query().Get("id") != "a+b/-=" {
			t.Errorf("invalid WebSocket route or negotiate token: %s", r.URL)
			http.NotFound(w, r)
			return
		}
		ws, err := websocket.Accept(w, r, nil)
		if err != nil {
			t.Error(err)
			return
		}
		defer ws.CloseNow()
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_, message, err := ws.Read(ctx)
		if err != nil || string(message) != "{\"protocol\":\"json\",\"version\":1}\x1e" {
			t.Errorf("invalid handshake %q: %v", message, err)
			return
		}
		// One WebSocket payload can contain several SignalR records.
		err = ws.Write(ctx, websocket.MessageText, []byte("{}\x1e{\"type\":6}\x1e"+
			"{\"type\":1,\"target\":\"RemoteProfileChanged\",\"arguments\":[{}]}\x1e"))
		if err != nil {
			t.Error(err)
			return
		}
		_, _, err = ws.Read(ctx)
		if err == nil || ctx.Err() != nil {
			t.Error("closing the Android socket did not promptly close SignalR")
			return
		}
		close(hubClosed)
	}))
	defer remote.Close()
	conn, helper := net.Pipe()
	t.Cleanup(func() { conn.Close(); helper.Close() })
	conn.SetDeadline(time.Now().Add(4 * time.Second))
	go servePush(helper, remote.Client())
	user, secret := "test", "secret"
	writeTestRequest(t, conn, request{Operation: "subscribe", Server: server{
		Type: "syncclipboard", URL: remote.URL + "/proxy", Username: &user, Password: &secret,
	}})
	for _, event := range []string{"connected", "changed"} {
		if reply := readTestResponse(t, conn); reply.Event != event {
			t.Fatalf("wanted %q, got %+v", event, reply)
		}
	}
	conn.Close()
	select {
	case <-hubClosed:
	case <-time.After(time.Second):
		t.Fatal("SignalR remained open after local cancellation")
	}
}

func fileTestConnection(t *testing.T, client *http.Client) net.Conn {
	t.Helper()
	conn, helper := net.Pipe()
	conn.SetDeadline(time.Now().Add(10 * time.Second))
	go func() {
		defer helper.Close()
		serveFiles(helper, client)
	}()
	t.Cleanup(func() { conn.Close() })
	return conn
}

func writeTestRequest(t *testing.T, conn net.Conn, req request) {
	t.Helper()
	data, err := json.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	if err := binary.Write(conn, binary.BigEndian, uint32(len(data))); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write(data); err != nil {
		t.Fatal(err)
	}
}

func readTestResponse(t *testing.T, conn net.Conn) response {
	t.Helper()
	var size uint32
	if err := binary.Read(conn, binary.BigEndian, &size); err != nil || size == 0 || size > maxFrame {
		t.Fatalf("invalid response size %d: %v", size, err)
	}
	data := make([]byte, size)
	if _, err := io.ReadFull(conn, data); err != nil {
		t.Fatal(err)
	}
	var resp response
	if err := json.Unmarshal(data, &resp); err != nil {
		t.Fatal(err)
	}
	return resp
}

func readTestDownload(t *testing.T, conn net.Conn) ([]byte, response) {
	t.Helper()
	if initial := readTestResponse(t, conn); initial.Error != "" {
		return nil, initial
	}
	var result bytes.Buffer
	for {
		var size uint32
		if err := binary.Read(conn, binary.BigEndian, &size); err != nil || size > fileChunk {
			t.Fatalf("invalid download chunk %d: %v", size, err)
		}
		if size == 0 {
			return result.Bytes(), readTestResponse(t, conn)
		}
		if _, err := io.CopyN(&result, conn, int64(size)); err != nil {
			t.Fatal(err)
		}
	}
}

func TestS3CompatibleServer(t *testing.T) {
	endpoint := os.Getenv("SYNCCLIPBOARD_TEST_S3_ENDPOINT")
	if endpoint == "" {
		t.Skip("Set SYNCCLIPBOARD_TEST_S3_ENDPOINT to a disposable S3-compatible server")
	}
	name, user, secret := "图片 +~*.png", "testuser", "testsecret"
	const bucket = "syncclipboard-test"
	target := server{Type: "s3", URL: endpoint, Username: &user, Password: &secret, Bucket: bucket, Prefix: "test/前缀 a"}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	client := &http.Client{Timeout: 10 * time.Second}
	base, err := newS3Request(ctx, target, http.MethodGet, "", nil)
	if err != nil {
		t.Fatal(err)
	}
	base.Method, base.URL.RawQuery = http.MethodPut, ""
	signS3(base, "us-east-1", user, secret, time.Now())
	res, err := client.Do(base)
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if !successful(res.StatusCode) && res.StatusCode != http.StatusConflict {
		t.Fatalf("could not create disposable bucket: %s", res.Status)
	}
	if result := transfer(client, request{Operation: "test", Server: target}); result.Error != "" {
		t.Fatal(result.Error)
	}

	preview := "test"
	payload := []byte("image bytes with S3 signing")
	size := int64(len(payload))
	conn := fileTestConnection(t, client)
	writeTestRequest(t, conn, request{Operation: "uploadFile", Server: target, FileName: name, Size: &size, Media: true,
		Profile: &profile{Type: "Image", DataName: &name, HasData: true, Text: &preview, Size: &size},
	})
	if result := readTestResponse(t, conn); result.Error != "" {
		t.Fatal(result.Error)
	}
	if _, err := conn.Write(payload); err != nil {
		t.Fatal(err)
	}
	if result := readTestResponse(t, conn); result.Error != "" {
		t.Fatal(result.Error)
	}
	writeTestRequest(t, conn, request{Operation: "downloadFile", Server: target, FileName: name, MaxSize: &size})
	data, reply := readTestDownload(t, conn)
	if reply.Error != "" || !bytes.Equal(payload, data) {
		t.Fatal(fmt.Errorf("S3 download: %+v (%d bytes)", reply, len(data)))
	}
}

func TestOfficialServer(t *testing.T) {
	endpoint := os.Getenv("SYNCCLIPBOARD_TEST_OFFICIAL_ENDPOINT")
	if endpoint == "" {
		t.Skip("Set SYNCCLIPBOARD_TEST_OFFICIAL_ENDPOINT to a disposable SyncClipboard Server")
	}
	user, secret := "testuser", "testsecret"
	target := server{Type: "syncclipboard", URL: endpoint, Username: &user, Password: &secret}
	client := &http.Client{CheckRedirect: followClipboardReadRedirect}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	events := make(chan string, 4)
	go func() {
		_ = listenSignalR(ctx, client, target, func(event string, _ *profile) error {
			select {
			case events <- event:
				return nil
			case <-ctx.Done():
				return ctx.Err()
			}
		})
	}()
	expect := func(event string) {
		t.Helper()
		select {
		case actual := <-events:
			if actual != event {
				t.Fatalf("got %q, want %q", actual, event)
			}
		case <-ctx.Done():
			t.Fatalf("did not receive %q from the official server", event)
		}
	}
	expect("connected")

	payload, err := base64.StdEncoding.DecodeString("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+rhn0AAAAASUVORK5CYII=")
	if err != nil {
		t.Fatal(err)
	}
	name, preview := "测试 + picture.png", ""
	dataHash := fmt.Sprintf("%X", sha256.Sum256(payload))
	hash := fmt.Sprintf("%X", sha256.Sum256([]byte(name+"|"+dataHash)))
	length := int64(len(payload))
	conn := fileTestConnection(t, client)
	writeTestRequest(t, conn, request{
		Operation: "uploadFile", Server: target, Media: true, FileName: name, Size: &length,
		Profile: &profile{Type: "Image", Hash: &hash, Text: &preview, HasData: true,
			DataName: &name, Size: &length, TransferDataHash: dataHash},
	})
	if err := readTestResponse(t, conn).Error; err != "" {
		t.Fatal(err)
	}
	if _, err := conn.Write(payload); err != nil {
		t.Fatal(err)
	}
	if err := readTestResponse(t, conn).Error; err != "" {
		t.Fatal(err)
	}
	expect("changed")
	got := transfer(client, request{Operation: "get", Server: target, Media: true})
	if got.Profile == nil || got.Profile.TransferDataHash != dataHash {
		t.Fatalf("unexpected official profile: %+v", got)
	}
	writeTestRequest(t, conn, request{Operation: "downloadFile", Server: target, FileName: name, MaxSize: &length})
	data, reply := readTestDownload(t, conn)
	if reply.Error != "" || !bytes.Equal(data, payload) {
		t.Fatalf("official file download failed: %+v, %d bytes", reply, len(data))
	}
}

func TestEngineUsesPushWhileGetIsBlocked(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/SyncClipboardHub/negotiate":
			io.WriteString(w, `{"connectionToken":"ok"}`)
		case "/SyncClipboardHub":
			ws, err := websocket.Accept(w, r, nil)
			if err != nil {
				t.Error(err)
				return
			}
			defer ws.CloseNow()
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			if _, _, err := ws.Read(ctx); err != nil {
				return
			}
			select {
			case <-started:
			case <-ctx.Done():
				return
			}
			event := fmt.Sprintf(`{"type":1,"target":"RemoteProfileChanged","arguments":[{"type":"Text","hash":"%x","text":"fresh","hasData":false}]}`, sha256.Sum256([]byte("fresh")))
			if err := ws.Write(ctx, websocket.MessageText, []byte("{}\x1e"+event+"\x1e")); err != nil {
				return
			}
			ws.Read(ctx)
		case "/SyncClipboard.json":
			once.Do(func() { close(started) })
			select {
			case <-release:
			case <-r.Context().Done():
				return
			}
			io.WriteString(w, `{"type":"Text","text":"old"}`)
		}
	}))
	defer remote.Close()
	d := syncDaemon{client: remote.Client(), queue: t.TempDir()}
	cfg := request{EngineKey: strings.Repeat("b", 64), Server: server{Type: "syncclipboard", URL: remote.URL},
		Engine: &engineSettings{Enabled: true, Push: true, Interval: 60000}}
	defer d.configure(request{Engine: &engineSettings{}})
	deadline := time.Now().Add(2 * time.Second)
	for {
		st := d.configure(cfg).Engine
		if st.Connected && st.PushConnected && st.Profile != nil && *st.Profile.Text == "fresh" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("push waited for blocked GET")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if pushedProfile([]json.RawMessage{json.RawMessage(`{}`)}) != nil {
		t.Fatal("incomplete push should trigger a fetch")
	}
	close(release)
}
