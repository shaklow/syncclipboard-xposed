package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

const unsignedPayload = "UNSIGNED-PAYLOAD"

var s3Bucket = regexp.MustCompile(`^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$`)
var s3Region = regexp.MustCompile(`^[a-z0-9-]+$`)

func newS3Request(ctx context.Context, target server, method, key string, body io.Reader) (*http.Request, error) {
	if !s3Bucket.MatchString(target.Bucket) || target.Username == nil || target.Password == nil ||
		*target.Username == "" || *target.Password == "" {
		return nil, errors.New("Invalid S3 bucket or credentials")
	}
	region := strings.TrimSpace(target.Region)
	if region == "" {
		region = "us-east-1"
	}
	if !s3Region.MatchString(region) {
		return nil, errors.New("Invalid S3 region")
	}
	endpoint := strings.TrimSpace(target.URL)
	customEndpoint := endpoint != ""
	if !customEndpoint {
		domain := "amazonaws.com"
		if strings.HasPrefix(region, "cn-") {
			domain += ".cn"
		}
		endpoint = "https://s3." + region + "." + domain
	}
	base, err := parseHTTPURL(endpoint)
	if err != nil {
		return nil, err
	}

	prefix := strings.Trim(strings.ReplaceAll(target.Prefix, "\\", "/"), "/")
	objectKey := key
	if prefix != "" && key != "" {
		objectKey = prefix + "/" + key
	}
	path := strings.TrimRight(base.Path, "/")
	if customEndpoint || target.PathStyle || (base.Scheme == "https" && strings.Contains(target.Bucket, ".")) {
		path += "/" + target.Bucket
	} else {
		base.Host = target.Bucket + "." + base.Host
	}
	if objectKey != "" {
		path += "/" + objectKey
	}
	if path == "" {
		path = "/"
	}
	base.Path, base.RawPath = path, encodeS3Path(path)
	if key == "" {
		query := url.Values{"list-type": {"2"}, "max-keys": {"1"}}
		if prefix != "" {
			query.Set("prefix", prefix)
		}
		base.RawQuery = strings.ReplaceAll(query.Encode(), "+", "%20")
	}
	req, err := http.NewRequestWithContext(ctx, method, base.String(), body)
	if err != nil {
		return nil, errors.New("Invalid S3 request")
	}
	signS3(req, region, *target.Username, *target.Password, time.Now())
	return req, nil
}

func encodeS3Path(path string) string {
	segments := strings.Split(path, "/")
	for i, segment := range segments {
		segments[i] = strings.ReplaceAll(url.QueryEscape(segment), "+", "%20")
	}
	return strings.Join(segments, "/")
}

func signS3(req *http.Request, region, access, secret string, now time.Time) {
	stamp := now.UTC().Format("20060102T150405Z")
	day := stamp[:8]
	const signedHeaders = "host;x-amz-content-sha256;x-amz-date"
	canonical := req.Method + "\n" + req.URL.EscapedPath() + "\n" + req.URL.RawQuery + "\n" +
		"host:" + req.Host + "\nx-amz-content-sha256:" + unsignedPayload + "\nx-amz-date:" + stamp + "\n\n" +
		signedHeaders + "\n" + unsignedPayload
	scope := day + "/" + region + "/s3/aws4_request"
	hash := sha256.Sum256([]byte(canonical))
	toSign := "AWS4-HMAC-SHA256\n" + stamp + "\n" + scope + "\n" + hex.EncodeToString(hash[:])
	key := signHMAC([]byte("AWS4"+secret), day)
	key = signHMAC(key, region)
	key = signHMAC(key, "s3")
	key = signHMAC(key, "aws4_request")
	req.Header.Set("X-Amz-Date", stamp)
	req.Header.Set("X-Amz-Content-Sha256", unsignedPayload)
	req.Header.Set("Authorization", "AWS4-HMAC-SHA256 Credential="+access+"/"+scope+
		", SignedHeaders="+signedHeaders+", Signature="+hex.EncodeToString(signHMAC(key, toSign)))
}

func signHMAC(key []byte, text string) []byte {
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte(text))
	return mac.Sum(nil)
}
