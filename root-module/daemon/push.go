package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/coder/websocket"
)

const signalRHub = "SyncClipboardHub"
const signalRSeparator = 0x1e

func servePush(conn net.Conn, client *http.Client) {
	conn.SetReadDeadline(time.Now().Add(12 * time.Second))
	req, err := readRequest(conn)
	if err != nil {
		return
	}
	if req.Operation != "subscribe" || req.Server.Type != "syncclipboard" {
		writeResponse(conn, response{Error: "SignalR requires SyncClipboard Server"})
		return
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer func() {
		cancel()
		conn.Close()
	}()
	// Closing the Android subscription cancels any negotiation or active WebSocket.
	go func() {
		var unused [1]byte
		conn.Read(unused[:])
		cancel()
	}()
	if err := listenSignalR(ctx, client, req.Server, func(event string, _ *profile) error {
		if event == "history" {
			return nil
		}
		return writeResponse(conn, response{Event: event})
	}); err != nil && ctx.Err() == nil {
		writeResponse(conn, response{Error: "SignalR connection ended"})
	}
}

func listenSignalR(ctx context.Context, client *http.Client, target server, emit func(string, *profile) error) error {
	hub, err := parseHTTPURL(target.URL)
	if err != nil {
		return err
	}
	hub.Path = strings.TrimRight(hub.Path, "/") + "/" + signalRHub
	hub.RawPath = ""
	token := negotiateSignalR(ctx, client, target, hub.String()+"/negotiate?negotiateVersion=1")
	header := make(http.Header)
	if target.Username != nil && target.Password != nil {
		req := &http.Request{Header: header}
		setBasicAuth(req, target)
	}
	if hub.Scheme == "https" {
		hub.Scheme = "wss"
	} else {
		hub.Scheme = "ws"
	}

	if token != "" {
		negotiated := *hub
		query := negotiated.Query()
		query.Set("id", token)
		negotiated.RawQuery = query.Encode()
		connected, err := readSignalR(ctx, client, negotiated.String(), header, emit)
		if connected || ctx.Err() != nil {
			return err
		}
	}
	_, err = readSignalR(ctx, client, hub.String(), header, emit)
	return err
}

func negotiateSignalR(ctx context.Context, client *http.Client, target server, endpoint string) string {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, http.NoBody)
	if err != nil {
		return ""
	}
	setBasicAuth(req, target)
	res, err := client.Do(req)
	if err != nil {
		return ""
	}
	defer res.Body.Close()
	var result struct {
		Token string `json:"connectionToken"`
		ID    string `json:"connectionId"`
	}
	if !successful(res.StatusCode) || json.NewDecoder(io.LimitReader(res.Body, 32*1024)).Decode(&result) != nil {
		return ""
	}
	if result.Token != "" {
		return result.Token
	}
	return result.ID
}

func readSignalR(ctx context.Context, client *http.Client, endpoint string, headers http.Header, emit func(string, *profile) error) (bool, error) {
	dialCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	socket, _, err := websocket.Dial(dialCtx, endpoint, &websocket.DialOptions{HTTPClient: client, HTTPHeader: headers})
	cancel()
	if err != nil {
		return false, err
	}
	defer socket.CloseNow()
	socket.SetReadLimit(maxFrame)
	handshakeCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	err = socket.Write(handshakeCtx, websocket.MessageText, []byte("{\"protocol\":\"json\",\"version\":1}\x1e"))
	cancel()
	if err != nil {
		return false, err
	}

	ctx, stopPing := context.WithCancel(ctx)
	defer stopPing()
	connected := false
	var pending []byte
	for {
		timeout := 45 * time.Second
		if !connected {
			timeout = 15 * time.Second
		}
		readCtx, cancel := context.WithTimeout(ctx, timeout)
		kind, data, err := socket.Read(readCtx)
		cancel()
		if err != nil {
			return connected, err
		}
		if kind != websocket.MessageText || len(pending)+len(data) > maxFrame {
			return connected, errors.New("invalid SignalR frame")
		}
		pending = append(pending, data...)
		for {
			record, rest, ok := bytes.Cut(pending, []byte{signalRSeparator})
			if !ok {
				break
			}
			pending = rest
			var msg struct {
				Type      int               `json:"type"`
				Target    string            `json:"target"`
				Arguments []json.RawMessage `json:"arguments"`
				Error     string            `json:"error"`
			}
			if err := json.Unmarshal(record, &msg); err != nil {
				return connected, err
			}
			if !connected {
				if msg.Error != "" || msg.Type != 0 {
					return false, errors.New("SignalR handshake rejected")
				}
				connected = true
				if err := emit("connected", nil); err != nil {
					return true, err
				}
				go sendSignalRPings(ctx, socket)
				continue
			}
			switch {
			case msg.Type == 1 && msg.Target == "RemoteProfileChanged":
				if err := emit("changed", pushedProfile(msg.Arguments)); err != nil {
					return true, err
				}
			case msg.Type == 1 && msg.Target == "RemoteHistoryChanged":
				if err := emit("history", nil); err != nil {
					return true, err
				}
			case msg.Type == 7:
				return true, errors.New("SignalR closed")
			}
		}
	}
}

func sendSignalRPings(ctx context.Context, socket *websocket.Conn) {
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			pingCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
			err := socket.Write(pingCtx, websocket.MessageText, []byte("{\"type\":6}\x1e"))
			cancel()
			if err != nil {
				return
			}
		}
	}
}

// A full profile is the same DTO returned by GET. Older servers and incomplete
// notifications still use the ordinary fetch path.
func pushedProfile(args []json.RawMessage) *profile {
	var p profile
	if len(args) == 0 || json.Unmarshal(args[0], &p) != nil || p.Hash == nil ||
		!sha256Hex.MatchString(*p.Hash) || (!isText(&p) && !isAttachment(&p)) {
		return nil
	}
	return &p
}
