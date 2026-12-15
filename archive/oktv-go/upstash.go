package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const defaultUpstashHTTPTimeout = 20 * time.Second

type UpstashClient struct {
	baseURL string
	token   string
	http    *http.Client
}

func NewUpstashClient(baseURL, token string) *UpstashClient {
	return &UpstashClient{
		baseURL: strings.TrimRight(baseURL, "/"),
		token:   token,
		http:    newTermuxDNSBypassHTTPClient(defaultUpstashHTTPTimeout),
	}
}

func (c *UpstashClient) Get(key string) (string, bool, error) {
	req, err := c.newRequest(http.MethodGet, "get", key)
	if err != nil {
		return "", false, err
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return "", false, err
	}
	defer resp.Body.Close()

	if resp.StatusCode >= 400 {
		return "", false, upstashStatusError("GET", resp)
	}

	var payload struct {
		Result *string `json:"result"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&payload); err != nil {
		return "", false, err
	}
	if payload.Result == nil || *payload.Result == "" {
		return "", false, nil
	}
	return *payload.Result, true, nil
}

func (c *UpstashClient) Set(key, value string) error {
	req, err := c.newRequest(http.MethodPost, "set", key, value)
	if err != nil {
		return err
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	if resp.StatusCode >= 400 {
		return upstashStatusError("SET", resp)
	}
	return nil
}

func (c *UpstashClient) newRequest(method, command string, args ...string) (*http.Request, error) {
	parts := []string{c.baseURL, command}
	for _, arg := range args {
		parts = append(parts, url.PathEscape(arg))
	}
	req, err := http.NewRequest(method, strings.Join(parts, "/"), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	return req, nil
}

func upstashStatusError(command string, resp *http.Response) error {
	body, _ := io.ReadAll(resp.Body)
	return fmt.Errorf("upstash %s failed: %s %s", command, resp.Status, strings.TrimSpace(string(body)))
}
