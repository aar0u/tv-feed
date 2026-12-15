package main

import (
	"embed"
	"encoding/json"
	"io/fs"
	"mime"
	"net/http"
	"net/url"
	"strings"
	"sync"
)

const remoteDevicesKey = "oktv:devices"

var devicesMu sync.Mutex

//go:embed static
var staticFS embed.FS

func handleDiscover(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeAPIError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	type resp struct {
		Devices []DeviceInfo `json:"devices"`
	}
	devices := discover()
	merged, err := saveDevices(devices)
	if err != nil {
		writeAPIError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if merged == nil {
		merged = []DeviceInfo{}
	}
	writeJSON(w, http.StatusOK, resp{Devices: merged})
}

func handleDevices(w http.ResponseWriter, r *http.Request) {
	var device DeviceInfo
	oldHost := strings.TrimSpace(r.URL.Query().Get("ip"))
	switch r.Method {
	case http.MethodGet:
	case http.MethodPost, http.MethodPut:
		if kind, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type")); kind != "application/json" {
			writeAPIError(w, http.StatusUnsupportedMediaType, "Expected JSON device data.")
			return
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&device); err != nil {
			writeAPIError(w, http.StatusBadRequest, "Invalid device data.")
			return
		}
		device.Name = strings.TrimSpace(device.Name)
		device.Host = strings.TrimRight(strings.TrimSpace(device.Host), "/")
		u, err := url.Parse(device.Host)
		if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || strings.ContainsAny(device.Host, "?#") {
			writeAPIError(w, http.StatusBadRequest, "Enter an HTTP or HTTPS address without credentials, a query, or a fragment.")
			return
		}
		if device.Name == "" {
			writeAPIError(w, http.StatusBadRequest, "Enter a device name.")
			return
		}
	case http.MethodDelete:
	default:
		writeAPIError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if (r.Method == http.MethodPut || r.Method == http.MethodDelete) && oldHost == "" {
		writeAPIError(w, http.StatusBadRequest, "Device address is required.")
		return
	}
	if r.Method != http.MethodGet {
		devicesMu.Lock()
		defer devicesMu.Unlock()
	}
	devices, err := loadDevices()
	if err != nil {
		writeAPIError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if r.Method != http.MethodGet {
		index := -1
		for i, saved := range devices {
			if saved.Host == oldHost {
				index = i
			}
			if r.Method != http.MethodDelete && saved.Host == device.Host && (r.Method == http.MethodPost || saved.Host != oldHost) {
				writeAPIError(w, http.StatusConflict, "A device already uses that address.")
				return
			}
		}
		switch {
		case r.Method == http.MethodPost:
			devices = append(devices, device)
		case index < 0:
			writeAPIError(w, http.StatusNotFound, "This device is no longer in the list.")
			return
		case r.Method == http.MethodPut:
			devices[index] = device
		case r.Method == http.MethodDelete:
			devices = append(devices[:index], devices[index+1:]...)
		}
		if err := storeDevices(devices); err != nil {
			writeAPIError(w, http.StatusInternalServerError, err.Error())
			return
		}
	}
	if devices == nil {
		devices = []DeviceInfo{}
	}
	writeJSON(w, http.StatusOK, map[string][]DeviceInfo{"devices": devices})
}

func writeJSON(w http.ResponseWriter, statusCode int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(statusCode)
	json.NewEncoder(w).Encode(v)
}

func writeAPIError(w http.ResponseWriter, statusCode int, msg string) {
	writeJSON(w, statusCode, map[string]string{"status": "error", "error": msg})
}

func deviceName(host string) string {
	devices, err := loadDevices()
	if err != nil {
		logMsg("", "读取设备列表失败: %v", err)
	}
	for _, d := range devices {
		if d.Host == host && d.Name != "" {
			return d.Name
		}
	}
	return host
}

// A single server serializes device writes; separate servers sharing the key can still overwrite each other.
func saveDevices(devices []DeviceInfo) ([]DeviceInfo, error) {
	devicesMu.Lock()
	defer devicesMu.Unlock()
	existing, err := loadDevices()
	if err != nil {
		return nil, err
	}
	before := len(existing)
	seen := make(map[string]bool)
	for _, d := range existing {
		seen[d.Host] = true
	}
	for _, d := range devices {
		if !seen[d.Host] {
			existing = append(existing, d)
			seen[d.Host] = true
		}
	}
	if len(existing) != before {
		if err := storeDevices(existing); err != nil {
			return nil, err
		}
	}
	return existing, nil
}

func storeDevices(devices []DeviceInfo) error {
	client, err := appUpstashClient()
	if err != nil {
		return err
	}
	data, err := json.Marshal(devices)
	if err != nil {
		return err
	}
	return client.Set(remoteDevicesKey, string(data))
}

func loadDevices() ([]DeviceInfo, error) {
	client, err := appUpstashClient()
	if err != nil {
		return nil, err
	}
	data, found, err := client.Get(remoteDevicesKey)
	if err != nil || !found {
		return nil, err
	}
	var devices []DeviceInfo
	if err := json.Unmarshal([]byte(data), &devices); err != nil {
		return nil, err
	}
	return devices, nil
}

func handleConfig(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		writeJSON(w, http.StatusOK, appConfig)
		return
	}
	if r.Method != http.MethodPost {
		writeAPIError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var cfg Config
	if err := json.NewDecoder(r.Body).Decode(&cfg); err != nil {
		writeAPIError(w, http.StatusBadRequest, err.Error())
		return
	}

	if cfg.SubSearchURL != "" {
		appConfig.SubSearchURL = cfg.SubSearchURL
	}
	if cfg.ProxyHost != "" {
		appConfig.ProxyHost = cfg.ProxyHost
	}
	if cfg.LastEp != "" {
		appConfig.LastEp = cfg.LastEp
	}
	if cfg.LastIdx >= 1 {
		appConfig.LastIdx = cfg.LastIdx
	}
	if cfg.LastFmt != "" {
		appConfig.LastFmt = cfg.LastFmt
	}
	if err := saveConfig(); err != nil {
		writeAPIError(w, http.StatusInternalServerError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]string{"status": "saved"})
}

func handleHistDirect(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeAPIError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var body struct {
		Host string `json:"host"`
		Mode string `json:"mode"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.Host == "" {
		writeAPIError(w, http.StatusBadRequest, "host is required")
		return
	}

	mode := body.Mode
	if mode == "" {
		mode = "capture"
	}
	if mode != "capture" && mode != "forward" {
		writeAPIError(w, http.StatusBadRequest, "invalid history mode")
		return
	}

	var result error
	if mode == "forward" {
		result = forward(body.Host)
	} else {
		result = captureWithSync(body.Host, deviceName(body.Host))
	}

	if result != nil {
		writeAPIError(w, http.StatusInternalServerError, result.Error())
	} else {
		msg := "Forward done"
		if mode == "capture" {
			msg = "Capture done"
		}
		writeJSON(w, http.StatusOK, map[string]string{"status": "ok", "message": msg})
	}
}

func handleSubDirect(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeAPIError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var body struct {
		Host   string `json:"host"`
		Ep     string `json:"ep"`
		Index  int    `json:"index"`
		Format string `json:"format"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.Host == "" || body.Ep == "" {
		writeAPIError(w, http.StatusBadRequest, "host and ep are required")
		return
	}

	if body.Index < 1 {
		body.Index = 1
	}
	if body.Format == "" {
		body.Format = "ass"
	}

	ep, season := parseEpSeason(body.Ep)
	if ep == "" {
		writeAPIError(w, http.StatusBadRequest, "invalid ep format")
		return
	}

	content, pickedFile, err := downloadSubtitle(ep, season, body.Index, body.Format)
	if err != nil {
		writeAPIError(w, http.StatusInternalServerError, err.Error())
		return
	}

	err = uploadSubtitle(content, pickedFile, body.Host)
	if err != nil {
		writeAPIError(w, http.StatusInternalServerError, err.Error())
	} else {
		writeJSON(w, http.StatusOK, map[string]string{"status": "ok", "message": "Subtitle uploaded: " + pickedFile})
	}
}

func startWebServer() {
	mux := http.NewServeMux()

	staticSub, _ := fs.Sub(staticFS, "static")
	staticServer := http.FileServer(http.FS(staticSub))
	mux.Handle("/", staticServer)
	mux.HandleFunc("/api/discover", handleDiscover)
	mux.HandleFunc("/api/devices", handleDevices)
	mux.HandleFunc("/api/config", handleConfig)
	mux.HandleFunc("/api/hist-direct", handleHistDirect)
	mux.HandleFunc("/api/sub-direct", handleSubDirect)

	addr := ":8080"
	hostIP := getLocalIP()
	if hostIP == "" {
		hostIP = "0.0.0.0"
	}
	logMsg("", "Web UI: http://%s%s", hostIP, addr)

	if err := http.ListenAndServe(addr, mux); err != nil {
		logMsg("", "Web server error: %v", err)
	}
}

func handleWebCommand() {
	startWebServer()
}
