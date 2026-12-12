package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
)

const (
	systemUIData   = "/data/user_de/0/com.android.systemui"
	rendezvous     = "syncclipboard-root-network-v1"
	fileRendezvous = "syncclipboard-root-files-v1"
	pushRendezvous = "syncclipboard-root-push-v1"
	maxFrame       = 1 << 20
)

var socketName = regexp.MustCompile(`^syncclipboard\.root\.v1\.[a-f0-9]{32}$`)
var moduleVersion = "dev"

type server struct {
	Type      string  `json:"type"`
	URL       string  `json:"url"`
	Username  *string `json:"username"`
	Password  *string `json:"password"`
	Region    string  `json:"region"`
	Bucket    string  `json:"bucketName"`
	Prefix    string  `json:"objectPrefix"`
	PathStyle bool    `json:"forcePathStyle"`
}

type profile struct {
	Type             string  `json:"type"`
	Hash             *string `json:"hash,omitempty"`
	Text             *string `json:"text"`
	HasData          bool    `json:"hasData"`
	DataName         *string `json:"dataName,omitempty"`
	Size             *int64  `json:"size,omitempty"`
	TransferDataHash string  `json:"transferDataHash,omitempty"`
	SyncedAt         string  `json:"syncedAt,omitempty"`
}

type request struct {
	Previous      string          `json:"previous,omitempty"`
	Session       int64           `json:"session"`
	AfterEvent    int64           `json:"afterEvent"`
	Engine        *engineSettings `json:"engine"`
	EngineKey     string          `json:"engineKey"`
	Operation     string          `json:"operation"`
	Server        server          `json:"server"`
	Profile       *profile        `json:"profile"`
	Media         bool            `json:"media"`
	Extended      bool            `json:"extended"`
	FileName      string          `json:"fileName"`
	Size          *int64          `json:"size"`
	MaxSize       *int64          `json:"maxSize"`
	HistoryID     string          `json:"historyId"`
	Page          int             `json:"page"`
	Types         int             `json:"types"`
	ModifiedAfter string          `json:"modifiedAfter"`
	Payload       json.RawMessage `json:"payload"`
	DataHash      string          `json:"dataHash"`
}

type response struct {
	Engine   *engineStatus   `json:"engine,omitempty"`
	Profile  *profile        `json:"profile,omitempty"`
	Error    string          `json:"error,omitempty"`
	Size     *int64          `json:"size,omitempty"`
	Event    string          `json:"event,omitempty"`
	Payload  json.RawMessage `json:"payload,omitempty"`
	DataHash string          `json:"dataHash,omitempty"`
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == "--version" {
		fmt.Println(moduleVersion)
		return
	}

	client := &http.Client{

		Transport: &http.Transport{
			DialContext:           (&net.Dialer{Timeout: 8 * time.Second}).DialContext,
			ForceAttemptHTTP2:     true,
			TLSHandshakeTimeout:   10 * time.Second,
			IdleConnTimeout:       30 * time.Second,
			ResponseHeaderTimeout: 20 * time.Second,
			MaxIdleConns:          4,
		},
		CheckRedirect: followClipboardReadRedirect,
	}
	state := os.Getenv("SYNCCLIPBOARD_ROOT_STATE")
	if state == "" {
		state = "/data/adb/.syncclipboard_root_network"
	}
	engine := &syncDaemon{client: client, changed: make(chan struct{}, 1), queue: filepath.Join(state, "queue")}
	lib, err := openLibrary(filepath.Join(state, "engine"))
	if err != nil {
		fmt.Fprintln(os.Stderr, "Could not open private history database")
		os.Exit(1)
	}
	engine.lib = lib
	engine.configPath = filepath.Join(lib.dir, "settings.bin")
	go engine.restore()
	go runEndpoint("syncclipboard-root-app-v1", func(conn net.Conn) { serveWithEngine(conn, client, engine, true) })
	go runEndpoint("syncclipboard-root-app-files-v1", func(conn net.Conn) { serveFilesWithEngine(conn, client, engine) })
	go runEndpoint("syncclipboard-root-app-network-v1", func(conn net.Conn) { serve(conn, client) })
	go engine.expire()
	go runEndpoint("syncclipboard-root-events-v1", engine.serveChanges)
	go runEndpoint(fileRendezvous, func(conn net.Conn) { serveFilesWithEngine(conn, client, engine) })
	go runEndpoint("syncclipboard-root-engine-v1", func(conn net.Conn) { serveWithEngine(conn, client, engine, false) })
	go runEndpoint(pushRendezvous, func(conn net.Conn) { servePush(conn, client) })
	runEndpoint(rendezvous, func(conn net.Conn) { serveWithEngine(conn, client, engine, false) })
}

func runEndpoint(marker string, handle func(net.Conn)) {
	for {
		conn, err := connectSystemUI(marker)
		if err == nil {
			handle(conn)
			conn.Close()
		}
		time.Sleep(2 * time.Second)
	}
}

func followClipboardReadRedirect(next *http.Request, via []*http.Request) error {
	first := via[0]
	last := via[len(via)-1]
	if first.Method != http.MethodGet || len(via) >= 10 || next.URL.User != nil ||
		first.Header.Get("X-Amz-Date") != "" || first.Header.Get("Upgrade") != "" {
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

func connectSystemUI(markerName string) (*net.UnixConn, error) {
	directory := systemUIData
	if strings.HasPrefix(markerName, "syncclipboard-root-app-") {
		directory = appData
	}
	info, err := os.Stat(directory)
	if err != nil {
		return nil, err
	}
	owner := info.Sys().(*syscall.Stat_t).Uid
	if owner == 0 {
		return nil, errors.New("SystemUI data directory has no app owner")
	}
	marker, err := os.OpenFile(directory+"/no_backup/"+markerName, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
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
	serveWithEngine(conn, client, nil, false)
}

func serveWithEngine(conn net.Conn, client *http.Client, engine *syncDaemon, app bool) {
	for {
		req, err := readRequest(conn)
		if err != nil {
			return
		}
		var reply response
		switch {
		case !app && (req.Operation == "appApply" || req.Operation == "appBind"):
			reply.Error = "App control channel required"
		case engine != nil && req.Operation == "appBind":
			reply = engine.bind(req)
		case engine != nil && req.Operation == "bridgeState":
			reply = engine.bridgeState(req)
		case !engine.resolve(&req):
			reply.Error = "Stale server reference"
		case engine != nil && req.Operation == "appApply":
			reply = engine.configure(req)
		case engine != nil && req.Operation == "local":
			reply = engine.local(req)
		case engine != nil && req.Operation == "engineState":
			reply = engine.readState(req)
		case engine != nil && req.Operation == "engineSync":
			reply = engine.configure(req)
		case engine != nil && req.Operation == "engineQueue":
			if err := engine.enqueue(req, nil); err != nil {
				reply.Error = err.Error()
			}
		default:
			reply = transfer(client, req)
		}
		if writeResponse(conn, reply) != nil {
			return
		}
	}
}

func readRequest(conn net.Conn) (request, error) {
	var req request
	var length uint32
	if err := binary.Read(conn, binary.BigEndian, &length); err != nil {
		return req, err
	}
	if length == 0 || length > maxFrame {
		return req, errors.New("invalid IPC frame length")
	}
	conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	defer conn.SetReadDeadline(time.Time{})
	body := make([]byte, length)
	if _, err := io.ReadFull(conn, body); err != nil {
		return req, err
	}
	err := json.Unmarshal(body, &req)
	return req, err
}

func writeResponse(conn net.Conn, result response) error {
	reply, err := json.Marshal(result)
	if err != nil {
		return err
	}
	if len(reply) > maxFrame {
		reply = []byte(`{"error":"Remote clipboard exceeds the IPC limit"}`)
	}
	conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
	if err := binary.Write(conn, binary.BigEndian, uint32(len(reply))); err != nil {
		return err
	}
	_, err = conn.Write(reply)
	return err
}

func transfer(client *http.Client, req request) response {
	// The Android metadata socket times out at 12s. Only replay read-only
	// operations, including the POST-based history query.
	switch req.Operation {
	case "historyQuery", "historyTime", "historyGet", "historyStatistics":
		budget, firstAttempt := 11*time.Second, 5*time.Second
		// New Android clients reserve a longer IPC deadline for paginated reads.
		if req.Extended && req.Operation == "historyQuery" {
			budget, firstAttempt = 65*time.Second, 30*time.Second
		}
		ctx, cancel := context.WithTimeout(context.Background(), budget)
		defer cancel()
		first, stop := context.WithTimeout(ctx, firstAttempt)
		reply := transferHistory(first, client, req, nil)
		stop()
		if reply.Error != historyUnavailable && reply.Error != historyReadFailure {
			return reply
		}
		client.CloseIdleConnections()
		return transferHistory(ctx, client, req, nil)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if strings.HasPrefix(req.Operation, "history") {
		return transferHistory(ctx, client, req, nil)
	}
	return transferProfile(ctx, client, req, false)
}
