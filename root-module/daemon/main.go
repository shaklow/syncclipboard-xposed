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
	Operation string   `json:"operation"`
	Server    server   `json:"server"`
	Profile   *profile `json:"profile"`
	Media     bool     `json:"media"`
	FileName  string   `json:"fileName"`
	Size      *int64   `json:"size"`
	MaxSize   *int64   `json:"maxSize"`
}

type response struct {
	Profile *profile `json:"profile,omitempty"`
	Error   string   `json:"error,omitempty"`
	Size    *int64   `json:"size,omitempty"`
	Event   string   `json:"event,omitempty"`
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == "--version" {
		fmt.Println(moduleVersion)
		return
	}

	client := &http.Client{

		Transport: &http.Transport{
			DialContext:           (&net.Dialer{Timeout: 4 * time.Second}).DialContext,
			ForceAttemptHTTP2:     true,
			IdleConnTimeout:       30 * time.Second,
			ResponseHeaderTimeout: 8 * time.Second,
			MaxIdleConns:          4,
		},
		CheckRedirect: followClipboardReadRedirect,
	}
	go runEndpoint(fileRendezvous, func(conn net.Conn) { serveFiles(conn, client) })
	go runEndpoint(pushRendezvous, func(conn net.Conn) { servePush(conn, client) })
	runEndpoint(rendezvous, func(conn net.Conn) { serve(conn, client) })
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
	info, err := os.Stat(systemUIData)
	if err != nil {
		return nil, err
	}
	owner := info.Sys().(*syscall.Stat_t).Uid
	if owner == 0 {
		return nil, errors.New("SystemUI data directory has no app owner")
	}
	marker, err := os.OpenFile(systemUIData+"/no_backup/"+markerName, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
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
		req, err := readRequest(conn)
		if err != nil {
			return
		}
		if writeResponse(conn, transfer(client, req)) != nil {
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
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	return transferProfile(ctx, client, req, false)
}
