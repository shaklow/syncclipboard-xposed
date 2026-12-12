package main

import (
	"context"
	"net/http"
	"testing"
)

func TestS3Addressing(t *testing.T) {
	user, secret := "test", "secret"
	target := server{Type: "s3", URL: "https://cos.ap-shanghai.myqcloud.com", Region: "ap-shanghai", Username: &user, Password: &secret, Bucket: "clip-123456", Prefix: "/desktop/a b/"}
	for _, tc := range []struct{ method, key, path string }{
		{"GET", "", "/?list-type=2&max-keys=1&prefix=desktop%2Fa%20b"},
		{"GET", "SyncClipboard.json", "/desktop/a%20b/SyncClipboard.json"},
		{"PUT", "SyncClipboard.json", "/desktop/a%20b/SyncClipboard.json"},
		{"GET", "file/a +~*.png", "/desktop/a%20b/file/a%20%2B~%2A.png"},
		{"PUT", "file/a +~*.png", "/desktop/a%20b/file/a%20%2B~%2A.png"},
	} {
		for _, force := range []bool{false, true} {
			target.PathStyle = force
			r, err := newS3Request(context.Background(), target, tc.method, tc.key, nil)
			if err != nil {
				t.Fatal(err)
			}
			host, path := "clip-123456.cos.ap-shanghai.myqcloud.com", tc.path
			if force {
				host = "cos.ap-shanghai.myqcloud.com"
				if tc.key == "" {
					path = path[1:]
				}
				path = "/clip-123456" + path
			}
			if r.Host != host || r.URL.RequestURI() != path || r.Header.Get("Authorization") == "" {
				t.Fatalf("%s %s, want %s%s", r.Host, r.URL.RequestURI(), host, path)
			}
		}
	}
	target.PathStyle = false
	target.URL = "http://127.0.0.1:9000/base"
	r, err := newS3Request(context.Background(), target, http.MethodGet, "SyncClipboard.json", nil)
	if err != nil || r.Host != "127.0.0.1:9000" || r.URL.Path != "/base/clip-123456/desktop/a b/SyncClipboard.json" {
		t.Fatal("IP endpoint needs path addressing", err)
	}
}
