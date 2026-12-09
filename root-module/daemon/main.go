package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"syscall"
	"time"
)

const (
	systemUIData = "/data/user_de/0/com.android.systemui"
	rendezvous   = "/no_backup/syncclipboard-root-network-v1"
	maxFrame     = 1 << 20
)

var socketName = regexp.MustCompile(`^syncclipboard\.root\.v1\.[a-f0-9]{32}$`)
var moduleVersion = "dev"

type server struct {
	Type     string  `json:"type"`
	URL      string  `json:"url"`
	Username *string `json:"username"`
	Password *string `json:"password"`
}

type profile struct {
	Type     string  `json:"type"`
	Hash     *string `json:"hash,omitempty"`
	Text     *string `json:"text"`
	HasData  bool    `json:"hasData"`
	DataName *string `json:"dataName,omitempty"`
	Size     *int64  `json:"size,omitempty"`
}

type request struct {
	Operation string   `json:"operation"`
	Server    server   `json:"server"`
	Profile   *profile `json:"profile"`
}

type response struct {
	Profile *profile `json:"profile,omitempty"`
	Error   string   `json:"error,omitempty"`
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == "--version" {
		fmt.Println(moduleVersion)
		return
	}

	client := &http.Client{
		Timeout: 8 * time.Second,
		Transport: &http.Transport{
			DialContext:       (&net.Dialer{Timeout: 4 * time.Second}).DialContext,
			ForceAttemptHTTP2: true,
			IdleConnTimeout:   30 * time.Second,
			MaxIdleConns:      4,
		},
		CheckRedirect: followClipboardReadRedirect,
	}
	for {
		conn, err := connectSystemUI()
		if err == nil {
			serve(conn, client)
			conn.Close()
		}
		time.Sleep(2 * time.Second)
	}
}

func followClipboardReadRedirect(next *http.Request, via []*http.Request) error {
	first := via[0]
	last := via[len(via)-1]
	if first.Method != http.MethodGet || len(via) >= 10 || next.URL.User != nil {
		return http.ErrUseLastResponse
	}
	sameOrigin := first.URL.Scheme == next.URL.Scheme &&
		strings.EqualFold(first.URL.Hostname(), next.URL.Hostname()) &&
		clipboardURLPort(first.URL) == clipboardURLPort(next.URL)
	if next.URL.Scheme != "https" && (next.URL.Scheme != "http" || !sameOrigin || last.URL.Scheme == "https") {
		return http.ErrUseLastResponse
	}
	if !sameOrigin {
		next.Header.Del("Authorization")
		next.Header.Del("Cookie")
		next.Header.Del("Referer")
	}
	return nil
}

func clipboardURLPort(u *url.URL) string {
	if port := u.Port(); port != "" {
		return port
	}
	if u.Scheme == "https" {
		return "443"
	}
	return "80"
}

func connectSystemUI() (*net.UnixConn, error) {
	info, err := os.Stat(systemUIData)
	if err != nil {
		return nil, err
	}
	owner := info.Sys().(*syscall.Stat_t).Uid
	if owner == 0 {
		return nil, errors.New("SystemUI data directory has no app owner")
	}
	marker, err := os.OpenFile(systemUIData+rendezvous, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer marker.Close()
	markerInfo, err := marker.Stat()
	if err != nil || !markerInfo.Mode().IsRegular() || markerInfo.Sys().(*syscall.Stat_t).Uid != owner {
		return nil, errors.New("unexpected SystemUI endpoint file")
	}
	name, err := io.ReadAll(io.LimitReader(marker, 128))
	if err != nil || !socketName.Match(name) {
		return nil, errors.New("invalid SystemUI endpoint")
	}
	return connectPeer(string(name), owner)
}

func connectPeer(name string, uid uint32) (*net.UnixConn, error) {
	conn, err := net.DialTimeout("unix", "@"+name, time.Second)
	if err != nil {
		return nil, err
	}
	socket := conn.(*net.UnixConn)
	if err := checkPeerUID(socket, uid); err != nil {
		socket.Close()
		return nil, err
	}
	return socket, nil
}

func checkPeerUID(socket *net.UnixConn, uid uint32) error {
	raw, err := socket.SyscallConn()
	if err != nil {
		return err
	}
	var cred *syscall.Ucred
	var readErr error
	if err := raw.Control(func(fd uintptr) {
		cred, readErr = syscall.GetsockoptUcred(int(fd), syscall.SOL_SOCKET, syscall.SO_PEERCRED)
	}); err != nil {
		return err
	}
	if readErr != nil {
		return readErr
	}
	if cred.Uid != uid {
		return errors.New("unexpected IPC peer UID")
	}
	return nil
}

func serve(conn net.Conn, client *http.Client) {
	for {
		var length uint32
		if err := binary.Read(conn, binary.BigEndian, &length); err != nil || length == 0 || length > maxFrame {
			return
		}
		conn.SetReadDeadline(time.Now().Add(3 * time.Second))
		body := make([]byte, length)
		if _, err := io.ReadFull(conn, body); err != nil {
			return
		}
		conn.SetReadDeadline(time.Time{})
		var req request
		if err := json.Unmarshal(body, &req); err != nil {
			return
		}
		reply, err := json.Marshal(transfer(client, req))
		if err != nil {
			return
		}
		if len(reply) > maxFrame {
			reply = []byte(`{"error":"Remote clipboard exceeds the IPC limit"}`)
		}
		conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
		if err := binary.Write(conn, binary.BigEndian, uint32(len(reply))); err != nil {
			return
		}
		if _, err := conn.Write(reply); err != nil {
			return
		}
	}
}

func transfer(client *http.Client, req request) response {
	if req.Server.Type != "syncclipboard" && req.Server.Type != "webdav" {
		return response{Error: "Root networking supports SyncClipboard Server and WebDAV"}
	}
	base, err := url.Parse(req.Server.URL)
	if err != nil || (base.Scheme != "http" && base.Scheme != "https") || base.Hostname() == "" ||
		base.User != nil || base.RawQuery != "" || base.ForceQuery || base.Fragment != "" {
		return response{Error: "Invalid HTTP server URL"}
	}
	endpoint := strings.TrimRight(base.String(), "/") + "/SyncClipboard.json"
	const propfind = "PROPFIND"
	var method string
	var body io.Reader
	switch req.Operation {
	case "get", "test":
		method = http.MethodGet
		if req.Operation == "test" && req.Server.Type == "webdav" {
			method = propfind
			endpoint = base.String()
		}
	case "put":
		method = http.MethodPut
		if !isText(req.Profile) {
			return response{Error: "Root networking can only upload text"}
		}
		data, err := json.Marshal(req.Profile)
		if err != nil {
			return response{Error: "Invalid text clipboard"}
		}
		body = bytes.NewReader(data)
	default:
		return response{Error: "Unknown clipboard operation"}
	}
	httpReq, err := http.NewRequest(method, endpoint, body)
	if err != nil {
		return response{Error: "Invalid HTTP request"}
	}
	if req.Server.Username != nil && req.Server.Password != nil {
		httpReq.SetBasicAuth(*req.Server.Username, *req.Server.Password)
	}
	if method == http.MethodPut {
		httpReq.Header.Set("Content-Type", "application/json")
	}
	if method == propfind {
		httpReq.Header.Set("Depth", "0")
	}
	res, err := client.Do(httpReq)
	if err != nil {
		return response{Error: "Clipboard server is unreachable"}
	}
	defer res.Body.Close()
	if method == propfind {
		if res.StatusCode != http.StatusMultiStatus {
			return response{Error: fmt.Sprintf("WebDAV server returned HTTP %d", res.StatusCode)}
		}
		return response{}
	}
	if res.StatusCode == http.StatusNotFound && method == http.MethodGet && req.Server.Type == "webdav" {
		return response{}
	}
	if res.StatusCode < 200 || res.StatusCode >= 300 {
		return response{Error: fmt.Sprintf("Clipboard server returned HTTP %d", res.StatusCode)}
	}
	if method == http.MethodPut {
		return response{}
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, maxFrame+1))
	if err != nil || len(data) > maxFrame {
		return response{Error: "Could not read remote clipboard"}
	}
	var remote *profile
	if json.Unmarshal(data, &remote) != nil || remote == nil || remote.Type == "" {
		return response{Error: "Invalid remote clipboard JSON"}
	}
	if req.Operation == "test" || !isText(remote) {
		return response{}
	}
	return response{Profile: remote}
}

func isText(data *profile) bool {
	return data != nil && data.Type == "Text" && data.Text != nil && !data.HasData &&
		(data.DataName == nil || strings.TrimSpace(*data.DataName) == "")
}
