package main

import (
	"archive/zip"
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"html"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	listenAddr             = ":9979"
	defaultIpPrefix        = "192.0.2."
	userAgent              = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/91.0.4472.124 Safari/537.36"
	bootstrapConfigFile    = "runtime.json"
	remoteConfigKey        = "oktv:config"
	remoteDeviceHistoryKey = "oktv:device_history"
	remoteDeviceConfigKey  = "oktv:device_config"
)

type Config struct {
	SubSearchURL    string `json:"subSearchURL"`
	ProxyHost       string `json:"proxyHost"`
	LastEp          string `json:"lastEp"`
	LastIdx         int    `json:"lastIdx"`
	LastFmt         string `json:"lastFmt"`
	LastCaptureTime string `json:"lastCaptureTime"`
	LastCaptureDev  string `json:"lastCaptureDev"`
}

type BootstrapConfig struct {
	UpstashURL   string `json:"upstashURL"`
	UpstashToken string `json:"upstashToken"`
}

type DeviceInfo struct {
	Name string `json:"name"`
	Host string `json:"ip"`
}

var (
	appConfig     Config
	upstashClient *UpstashClient
)

func logMsg(tag, format string, args ...interface{}) {
	msg := fmt.Sprintf(format, args...)
	timestamp := time.Now().Format("01-02 15:04")
	if tag != "" {
		fmt.Printf("[%s] [%s] %s\n", timestamp, tag, msg)
	} else {
		fmt.Printf("[%s] %s\n", timestamp, msg)
	}
}

func initialRemoteConfig() Config {
	return Config{
		SubSearchURL: "https://www.opensubtitles.org/en/ssearch/sublanguageid-eng/idmovie-22054",
		ProxyHost:    "proxy.example",
	}
}

func readBootstrapConfig() (BootstrapConfig, error) {
	path, err := findBootstrapConfigPath()
	if err != nil {
		return BootstrapConfig{}, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return BootstrapConfig{}, fmt.Errorf("read bootstrap config %s: %w", path, err)
	}

	var cfg BootstrapConfig
	if err := json.Unmarshal(data, &cfg); err != nil {
		return BootstrapConfig{}, fmt.Errorf("parse bootstrap config %s: %w", path, err)
	}
	if cfg.UpstashURL == "" || cfg.UpstashToken == "" {
		return BootstrapConfig{}, fmt.Errorf("bootstrap config %s requires upstashURL and upstashToken", path)
	}
	return cfg, nil
}

func findBootstrapConfigPath() (string, error) {
	for _, dir := range bootstrapConfigDirs() {
		path := filepath.Join(dir, bootstrapConfigFile)
		if _, err := os.Stat(path); err == nil {
			return path, nil
		} else if !os.IsNotExist(err) {
			return "", fmt.Errorf("stat bootstrap config %s: %w", path, err)
		}
	}
	return "", fmt.Errorf("bootstrap config %s not found in binary, home, or source directory", bootstrapConfigFile)
}

func bootstrapConfigDirs() []string {
	dirs := make([]string, 0, 3)
	seen := make(map[string]bool)
	add := func(path string) {
		if path == "" || seen[path] {
			return
		}
		seen[path] = true
		dirs = append(dirs, path)
	}

	if exe, err := os.Executable(); err == nil {
		add(filepath.Dir(exe))
	}
	if home, err := os.UserHomeDir(); err == nil {
		add(home)
	}
	_, sourceFile, _, ok := runtime.Caller(0)
	if ok {
		add(filepath.Dir(sourceFile))
	}
	return dirs
}

func loadConfig() error {
	bootstrap, err := readBootstrapConfig()
	if err != nil {
		return err
	}

	upstashClient = NewUpstashClient(bootstrap.UpstashURL, bootstrap.UpstashToken)
	remoteConfig, found, err := loadRemoteConfig()
	if err != nil {
		return fmt.Errorf("load remote config: %w", err)
	}
	if !found {
		appConfig = initialRemoteConfig()
		if err := saveConfig(); err != nil {
			return fmt.Errorf("init remote config: %w", err)
		}
		logMsg("", "远端配置不存在，已初始化 %s", remoteConfigKey)
		return nil
	}

	appConfig = remoteConfig
	fillConfigDefaults(&appConfig)
	return nil
}

func fillConfigDefaults(cfg *Config) {
	defaults := initialRemoteConfig()
	if cfg.SubSearchURL == "" {
		cfg.SubSearchURL = defaults.SubSearchURL
	}
	if cfg.ProxyHost == "" {
		cfg.ProxyHost = defaults.ProxyHost
	}
}

func loadRemoteConfig() (Config, bool, error) {
	client, err := appUpstashClient()
	if err != nil {
		return Config{}, false, err
	}
	data, found, err := client.Get(remoteConfigKey)
	if err != nil || !found {
		return Config{}, found, err
	}

	var cfg Config
	if err := json.Unmarshal([]byte(data), &cfg); err != nil {
		return Config{}, false, err
	}
	return cfg, true, nil
}

func saveConfig() error {
	data, err := json.Marshal(appConfig)
	if err != nil {
		logMsg("", "保存配置失败: %v", err)
		return err
	}
	client, err := appUpstashClient()
	if err != nil {
		return err
	}
	if err := client.Set(remoteConfigKey, string(data)); err != nil {
		logMsg("", "写入远端配置失败: %v", err)
		return err
	}
	return nil
}

func main() {
	loc := time.FixedZone("Asia/Singapore", 8*3600)
	time.Local = loc

	if err := loadConfig(); err != nil {
		logMsg("", "加载配置失败: %v", err)
		os.Exit(1)
	}

	args := os.Args
	// Fix Android/Termux args: shift if args[1] is a duplicate of exe name
	if len(args) > 1 && strings.ContainsAny(args[1], "/\\") {
		args = append(args[:1], args[2:]...)
	}
	if len(args) > 1 && args[1] == "tv" {
		args = append(args[:1], args[2:]...)
	}

	if len(args) >= 2 {
		switch args[1] {
		case "hist":
			handleHistCommand(len(args) > 2 && args[2] == "f")
			return
		case "sub":
			handleSubCommand(args[2:])
			return
		case "web":
			handleWebCommand()
			return
		}
	}

	logMsg("", "[Usage] tv hist [f (forward)] | sub <ep> [index] [format] | web")
}

func capture(host string) {
	err := captureHistory(host, 0, func() error {
		go func() {
			time.Sleep(time.Second)
			os.Exit(0)
		}()
		return nil
	})
	if err != nil {
		logMsg("", "接收失败: %v", err)
	}
}

func captureWithSync(host string, devName string) error {
	return captureHistory(host, 10*time.Second, func() error {
		appConfig.LastCaptureTime = time.Now().Format("01-02 15:04")
		appConfig.LastCaptureDev = devName
		return saveConfig()
	})
}

func captureHistory(host string, timeout time.Duration, onCaptured func() error) error {
	localIP := getLocalIP()
	if localIP == "" {
		return fmt.Errorf("local IP not available")
	}
	targetURL := fmt.Sprintf("%s/action?do=sync&mode=2&type=history", host)
	logMsg("", "请求历史: %s (回调地址: %s%s)", targetURL, localIP, listenAddr)

	resultChan := make(chan error, 1)
	listener, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return fmt.Errorf("callback listen failed: %v", err)
	}
	srv := &http.Server{Addr: listenAddr}
	finish := func(err error) {
		select {
		case resultChan <- err:
		default:
		}
		go srv.Shutdown(context.Background())
	}
	var saveOnce sync.Once
	var saveErr error
	save := func(vals url.Values) error {
		saveOnce.Do(func() {
			saveErr = saveDeviceSyncData(vals)
			if saveErr == nil && onCaptured != nil {
				saveErr = onCaptured()
			}
			if saveErr == nil {
				logMsg("", "✓ 记录已捕获: %s / %s", remoteDeviceHistoryKey, remoteDeviceConfigKey)
			}
		})
		return saveErr
	}

	go func() {
		client := &http.Client{Timeout: 3 * time.Second}
		resp, err := client.PostForm(targetURL, url.Values{
			"device": {fmt.Sprintf(`{"uuid":"r1","name":"Relay","ip":"http://%s%s","type":1}`, localIP, listenAddr)},
			"config": {`{"id":1,"type":0,"url":"http://subscription.example/"}`},
		})
		if err != nil {
			finish(fmt.Errorf("capture request failed: %w", err))
			return
		}
		defer resp.Body.Close()
		vals, err := parseCaptureResponse(resp)
		if err != nil {
			finish(err)
		} else if vals != nil {
			finish(save(vals))
		}
	}()

	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		logMsg("", "收到回调请求: %s %s (长度: %d)", r.Method, r.URL.String(), len(body))

		vals, _ := url.ParseQuery(string(body))
		if err := save(vals); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			finish(err)
			return
		}
		fmt.Fprint(w, "OK")
		finish(nil)
	})

	srv.Handler = mux
	logMsg("", "等待回调监听中 (端口%s)...", listenAddr)

	go func() {
		if err := srv.Serve(listener); err != nil && err != http.ErrServerClosed {
			select {
			case resultChan <- err:
			default:
			}
		}
	}()

	if timeout <= 0 {
		return <-resultChan
	}

	select {
	case err := <-resultChan:
		return err
	case <-time.After(timeout):
		srv.Shutdown(context.Background())
		return fmt.Errorf("capture timeout: no callback received")
	}
}

func parseCaptureResponse(resp *http.Response) (url.Values, error) {
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("capture request failed: status %d", resp.StatusCode)
	}
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, fmt.Errorf("capture response: %w", err)
	}
	if bytes.Equal(bytes.TrimSpace(body), []byte("OK")) {
		return nil, nil
	}
	var payload struct {
		Config  json.RawMessage `json:"config"`
		Targets json.RawMessage `json:"targets"`
	}
	if err := json.Unmarshal(body, &payload); err != nil {
		return nil, fmt.Errorf("invalid capture response: %w", err)
	}
	return url.Values{"config": {string(payload.Config)}, "targets": {string(payload.Targets)}}, nil
}

func forward(host string) error {
	vals, err := loadDeviceSyncData()
	if err != nil {
		return err
	}

	targetURL := fmt.Sprintf("%s/action?do=sync&mode=0&type=history", host)
	logMsg("", "Forward -> %s", targetURL)
	client := newTermuxDNSBypassHTTPClient(10 * time.Second)
	resp, err := client.PostForm(targetURL, vals)
	if err != nil {
		return fmt.Errorf("forward failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 400 {
		return fmt.Errorf("forward failed: status %d", resp.StatusCode)
	}
	logMsg("", "✓ Status: %d", resp.StatusCode)
	return nil
}

func saveDeviceSyncData(vals url.Values) error {
	deviceConfig := vals.Get("config")
	deviceHistory := vals.Get("targets")
	if deviceConfig == "" || deviceHistory == "" {
		return fmt.Errorf("callback missing config or targets")
	}
	if rows, err := parseHistory(deviceHistory); err != nil {
		return fmt.Errorf("invalid targets: %v", err)
	} else if len(rows) == 0 {
		// e.g. a freshly installed FongMi: replacing the cloud copy with nothing would lose it
		return fmt.Errorf("设备历史为空，未覆盖云端记录")
	}
	client, err := appUpstashClient()
	if err != nil {
		return err
	}
	// Merge into the stored history of the same config instead of replacing it: new FongMi exports only its
	// newest 60 rows, so a replace would drop everything older (see mergeHistory).
	oldConfig, configFound, err := client.Get(remoteDeviceConfigKey)
	if err != nil {
		return err
	}
	if configFound && sameConfigURL(oldConfig, deviceConfig) {
		oldHistory, historyFound, err := client.Get(remoteDeviceHistoryKey)
		if err != nil {
			return err
		}
		if historyFound {
			merged, kept, dropped, err := mergeHistory(oldHistory, deviceHistory)
			if err != nil {
				return err
			}
			logMsg("", "合并云端记录: 保留旧记录 %d 条, 按设备删除 %d 条", kept, dropped)
			deviceHistory = merged
		}
	} else if configFound {
		logMsg("", "配置地址不同，云端记录被替换")
	}
	if err := client.Set(remoteDeviceConfigKey, deviceConfig); err != nil {
		return err
	}
	return client.Set(remoteDeviceHistoryKey, deviceHistory)
}

func loadDeviceSyncData() (url.Values, error) {
	client, err := appUpstashClient()
	if err != nil {
		return nil, err
	}
	deviceConfig, configFound, err := client.Get(remoteDeviceConfigKey)
	if err != nil {
		return nil, err
	}
	deviceHistory, historyFound, err := client.Get(remoteDeviceHistoryKey)
	if err != nil {
		return nil, err
	}
	if !configFound || !historyFound {
		return nil, fmt.Errorf("remote history not found: %s / %s", remoteDeviceConfigKey, remoteDeviceHistoryKey)
	}

	vals := url.Values{}
	vals.Set("config", deviceConfig)
	vals.Set("targets", deviceHistory)
	return vals, nil
}

func appUpstashClient() (*UpstashClient, error) {
	if upstashClient == nil {
		return nil, fmt.Errorf("upstash config is required")
	}
	return upstashClient, nil
}

func getLocalIP() string {
	conn, err := net.Dial("udp", "8.8.8.8:80")
	if err != nil {
		logMsg("", "获取本机 IP 失败: %v", err)
		return ""
	}
	localIP := strings.Split(conn.LocalAddr().String(), ":")[0]
	conn.Close()
	return localIP
}

func getLocalIPPrefix() string {
	// Check if IP prefix is set via environment variable
	if prefix := os.Getenv("IP_PFIX"); prefix != "" {
		return prefix
	}

	localIP := getLocalIP()
	if idx := strings.LastIndex(localIP, "."); idx != -1 {
		prefix := localIP[:idx+1]
		logMsg("", "IP prefix: %s (set IP_PFIX env to override)", prefix)
		return prefix
	}
	return defaultIpPrefix
}

func discover() []DeviceInfo {
	prefix := getLocalIPPrefix()

	// 1. 设置总生命周期 (Context)：
	// 即使某个协程因为极端网络原因挂起，ctx 也会在 8s 后强制取消所有关联请求。
	// 这是防止 Goroutine 泄露的第一道防线。
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	// 具有"协同关系"的并发组件聚合在一起
	var (
		devices []DeviceInfo
		mu      sync.Mutex     // 保护 devices 切片，防止并发写入冲突
		wg      sync.WaitGroup // 追踪所有启动的协程，确保主函数等待它们完成
		// 设置单个请求超时，远小于总超时，提高扫描效率
		client = &http.Client{Timeout: 1800 * time.Millisecond}
	)

	logMsg("", "正在扫描 %s1-255...", prefix)

	for i := 1; i <= 255; i++ {
		wg.Add(1)
		go func(ip string) {
			defer wg.Done() // 确保无论如何最后都会通知 WaitGroup

			// 2. 绑定 Context (资源泄露预防)：
			// 使用 NewRequestWithContext。如果外部 ctx 超时或取消，
			// 这个特定的 HTTP 请求会立即中断，释放底层的 TCP 连接。
			req, _ := http.NewRequestWithContext(ctx, "GET", fmt.Sprintf("http://%s:9978/device", ip), nil)
			resp, err := client.Do(req)
			if err != nil {
				// 如果请求失败（超时、拒绝连接等），直接返回，
				// 此时 wg.Done() 会执行，协程安全结束。
				return
			}
			// 3. 及时关闭 Body (资源泄露预防)：
			// 必须在 err 检查之后。resp.Body.Close() 会将连接放回池中或彻底关闭。
			// 否则会造成大量的 TCP 连接处于 CLOSE_WAIT 状态，耗尽文件句柄。
			defer resp.Body.Close()

			if resp.StatusCode == 200 {
				var dev DeviceInfo
				// 使用 Decoder 直接从流中读取，比 ReadAll 更省内存
				if json.NewDecoder(resp.Body).Decode(&dev) == nil {
					// 4. 线程安全 (Concurrency Safety)：
					// devices 切片不是并发安全的，多个协程同时 append 会导致数据丢失或 panic。
					// 必须加锁保护。由于这里是局域网扫描，锁的竞争很轻微，性能损耗忽略不计。
					if dev.Host == "" {
						dev.Host = fmt.Sprintf("http://%s:9978", ip)
					} // 容错处理
					mu.Lock()
					devices = append(devices, dev)
					mu.Unlock()
				}
			}
		}(fmt.Sprintf("%s%d", prefix, i))
	}

	// 5. 等待所有协程结束：
	// 这里会阻塞直到 255 个协程全部运行到 wg.Done()。
	// 配合 client.Timeout 和 ctx.Timeout，保证了该函数绝对不会死锁。
	wg.Wait()
	return devices
}

func selectDevice(devices []DeviceInfo) string {
	if len(devices) == 0 {
		return ""
	}

	if len(devices) == 1 {
		dev := devices[0]
		logMsg("", "发现设备: %s (%s)", yellow(dev.Name), dev.Host)
		return dev.Host
	}

	logMsg("", "发现 %d 个设备:", len(devices))
	for i, dev := range devices {
		fmt.Printf("    [%d] %s (%s)\n", i+1, yellow(dev.Name), dev.Host)
	}
	fmt.Printf("\n[*] 请选择设备编号 (1-%d, q退出): ", len(devices))

	reader := bufio.NewReader(os.Stdin)
	input, _ := reader.ReadString('\n')
	input = strings.TrimSpace(input)
	if input == "q" || input == "Q" || input == "" {
		return ""
	}

	var choice int
	if _, err := fmt.Sscanf(input, "%d", &choice); err != nil || choice < 1 || choice > len(devices) {
		logMsg("", "输入无效，退出程序")
		return ""
	}
	return devices[choice-1].Host
}

func handleHistCommand(forwardMode bool) {
	modeName := "接收"
	if forwardMode {
		modeName = "转发"
	}
	logMsg("", "%s模式...", green(modeName))

	devices := discover()
	if len(devices) == 0 {
		logMsg("", "未发现任何设备")
		return
	}

	targetHost := selectDevice(devices)
	if targetHost == "" {
		return
	}

	if forwardMode {
		if err := forward(targetHost); err != nil {
			logMsg("", "转发失败: %v", err)
		}
	} else {
		capture(targetHost)
	}
}

func parseEpSeason(input string) (ep, season string) {
	input = strings.ToLower(strings.TrimSpace(input))
	re := regexp.MustCompile(`^s?(\d+)\s*e\s*(\d+)$`)
	if m := re.FindStringSubmatch(input); m != nil {
		season = m[1]
		ep = m[2]
		return
	}
	re2 := regexp.MustCompile(`^e?(\d+)$`)
	if m := re2.FindStringSubmatch(input); m != nil {
		ep = m[1]
	}
	return
}

func handleSubCommand(args []string) {
	if len(args) == 0 {
		logMsg("", "[Search]  %s", appConfig.SubSearchURL)
		logMsg("", "[Usage]   tv sub <ep> [index] [format]")
		logMsg("", "  ep:     4, 04, e4, s06e04, S6E4 ...")
		logMsg("", "  index:  subtitle file index (default: 1)")
		logMsg("", "  format: subtitle format ass|srt (default: ass)")
		return
	}

	ep, season := parseEpSeason(args[0])
	if ep == "" {
		logMsg("", "无法解析集号: %s", args[0])
		return
	}
	index := 1
	format := "ass"

	if len(args) >= 2 {
		i, err := strconv.Atoi(args[1])
		if err != nil {
			logMsg("", "参数 index '%s' 必须是数字 (例如: tv sub %s 1 %s)", args[1], ep, format)
			return
		}
		index = i
	}

	if len(args) >= 3 {
		format = args[2]
	}

	logMsg("", "%s模式...", green("字幕"))
	content, pickedFile, err := downloadSubtitle(ep, season, index, format)
	if err != nil {
		logMsg("", "字幕下载失败: %v", err)
		return
	}

	devices := discover()
	if len(devices) == 0 {
		logMsg("", "未发现任何设备")
		return
	}

	targetHost := selectDevice(devices)
	if targetHost == "" {
		return
	}

	if err := uploadSubtitle(content, pickedFile, targetHost); err != nil {
		logMsg("", "字幕上传失败: %v", err)
	}
}

func cleanOldCaches(currentEp string) {
	entries, _ := os.ReadDir(".")
	for _, entry := range entries {
		name := entry.Name()
		if !entry.IsDir() && strings.HasPrefix(name, "sub_") && strings.HasSuffix(name, ".zip") {
			if name != fmt.Sprintf("sub_%s.zip", currentEp) {
				if err := os.Remove(name); err == nil {
					logMsg("", "删除旧缓存: %s", name)
				}
			}
		}
	}
}

func proxiedURL(targetURL string) string {
	proxyHost := strings.TrimRight(appConfig.ProxyHost, "/")
	if !strings.HasPrefix(proxyHost, "http://") && !strings.HasPrefix(proxyHost, "https://") {
		proxyHost = "http://" + proxyHost
	}
	return fmt.Sprintf("%s/url?url=%s&raw=1", proxyHost, url.QueryEscape(targetURL))
}

func compactHTMLSnippet(s string, limit int) string {
	text := strings.TrimSpace(s)
	if text == "" {
		return ""
	}
	text = regexp.MustCompile(`(?s)<[^>]*>`).ReplaceAllString(text, " ")
	text = html.UnescapeString(strings.Join(strings.Fields(text), " "))
	runes := []rune(text)
	if len(runes) > limit {
		return string(runes[:limit]) + "..."
	}
	return text
}

func downloadSubtitle(ep string, season string, index int, format string) ([]byte, string, error) {
	cacheFile := fmt.Sprintf("sub_%s.zip", ep)

	var zipData []byte
	var err error

	if _, err := os.Stat(cacheFile); err == nil {
		logMsg("", "使用本地缓存: %s", cacheFile)
		zipData, err = os.ReadFile(cacheFile)
		if err != nil {
			return nil, "", fmt.Errorf("read subtitle cache failed: %v", err)
		}
	} else {
		logMsg("", "从 Web 检索 Ep %s...", ep)
		if season != "" {
			logMsg("", "Season: %s", season)
		}
		logMsg("", "Search: ep=%s season=%s index=%d format=%s", ep, season, index, format)
		logMsg("", "Search URL: %s", appConfig.SubSearchURL)

		client := newTermuxDNSBypassHTTPClient(20 * time.Second)
		searchURL := proxiedURL(appConfig.SubSearchURL)
		logMsg("", "Search proxy GET: %s", searchURL)
		req, _ := http.NewRequest("GET", searchURL, nil)
		req.Header.Set("User-Agent", userAgent)

		resp, err := client.Do(req)
		if err != nil {
			logMsg("", "请求失败: %v", err)
			return nil, "", fmt.Errorf("subtitle search request failed: %v", err)
		}
		defer resp.Body.Close()
		html, _ := io.ReadAll(resp.Body)
		logMsg("", "响应: %d (%d bytes)", resp.StatusCode, len(html))

		searchHTML := string(html)
		responseSnippet := compactHTMLSnippet(searchHTML, 200)

		if resp.StatusCode != 200 {
			logMsg("", "HTTP %d, 跳过解析", resp.StatusCode)
			if responseSnippet != "" {
				logMsg("", "响应片段: %s", responseSnippet)
				return nil, "", fmt.Errorf("subtitle search failed: status %d: %s", resp.StatusCode, responseSnippet)
			}
			return nil, "", fmt.Errorf("subtitle search failed: status %d", resp.StatusCode)
		}

		if len(searchHTML) < 1000 {
			logMsg("", "响应片段: %s", responseSnippet)
		}

		var targetHTML string
		if season != "" {
			reSeason := regexp.MustCompile(regexp.QuoteMeta(fmt.Sprintf(`id="season-%s"`, season)))
			seasonIdx := reSeason.FindStringIndex(searchHTML)
			if seasonIdx == nil {
				logMsg("", "未找到 Season %s 的内容", season)
				return nil, "", fmt.Errorf("season %s not found", season)
			}
			afterSeason := searchHTML[seasonIdx[0]:]
			nextSeasonRe := regexp.MustCompile(`id="season-\d+"`)
			nextSeasonIdx := nextSeasonRe.FindStringIndex(afterSeason[1:])
			if nextSeasonIdx != nil {
				targetHTML = afterSeason[:nextSeasonIdx[0]+1]
			} else {
				targetHTML = afterSeason
			}
		} else {
			targetHTML = searchHTML
		}

		normalizedEp := strings.TrimLeft(ep, "0")
		if normalizedEp == "" {
			normalizedEp = "0"
		}
		pattern := fmt.Sprintf(`(?s)itemprop="episodeNumber"[^>]*>\s*0*%s\s*</span>.*?href="(/download/[^"]+)"`, regexp.QuoteMeta(normalizedEp))
		re := regexp.MustCompile(pattern)
		match := re.FindStringSubmatch(targetHTML)
		if match == nil {
			logMsg("", "未找到 Ep %s 的下载链接", ep)
			logMsg("", "pattern: %s", pattern)
			if len(searchHTML) < 1000 && responseSnippet != "" {
				return nil, "", fmt.Errorf("episode %s download link not found: %s", ep, responseSnippet)
			}
			return nil, "", fmt.Errorf("episode %s download link not found", ep)
		}

		u, _ := url.Parse(appConfig.SubSearchURL)
		originalURL := fmt.Sprintf("%s://%s%s", u.Scheme, u.Host, match[1])
		downloadURL := proxiedURL(originalURL)
		logMsg("", "Download URL: %s", originalURL)
		logMsg("", "Download proxy GET: %s", downloadURL)

		req, _ = http.NewRequest("GET", downloadURL, nil)
		req.Header.Set("User-Agent", userAgent)
		respDL, err := client.Do(req)
		if err != nil {
			logMsg("", "下载失败: %v", err)
			return nil, "", fmt.Errorf("subtitle download failed: %v", err)
		}
		defer respDL.Body.Close()
		if respDL.StatusCode != 200 {
			logMsg("", "下载失败: HTTP %d", respDL.StatusCode)
			return nil, "", fmt.Errorf("subtitle download failed: status %d", respDL.StatusCode)
		}
		zipData, _ = io.ReadAll(respDL.Body)
		if !bytes.HasPrefix(zipData, []byte("PK")) {
			logMsg("", "下载内容不是有效的 ZIP 文件")
			return nil, "", fmt.Errorf("downloaded subtitle is not a valid ZIP")
		}
		if err := os.WriteFile(cacheFile, zipData, 0644); err != nil {
			logMsg("", "写入字幕缓存失败: %v", err)
			return nil, "", fmt.Errorf("write subtitle cache failed: %v", err)
		}

		cleanOldCaches(ep)
	}

	reader, err := zip.NewReader(bytes.NewReader(zipData), int64(len(zipData)))
	if err != nil {
		logMsg("", "解析 ZIP 失败: %v", err)
		os.Remove(cacheFile)
		return nil, "", fmt.Errorf("parse subtitle ZIP failed: %v", err)
	}

	var subs []string
	for _, f := range reader.File {
		if strings.HasSuffix(strings.ToLower(f.Name), strings.ToLower(format)) {
			subs = append(subs, f.Name)
		}
	}

	if len(subs) == 0 {
		logMsg("", "ZIP 内未找到 %s 文件", format)
		return nil, "", fmt.Errorf("ZIP contains no %s subtitle", format)
	}

	if index < 1 {
		index = 1
	} else if index > len(subs) {
		index = len(subs)
	}

	logMsg("", "发现 %d 个字幕:", len(subs))
	for i, s := range subs {
		displayNum := i + 1
		tag := "  "
		numTag := fmt.Sprintf("[%d]", displayNum)
		if displayNum == index {
			tag = green("->")
			numTag = yellow(fmt.Sprintf("[%d]", displayNum))
		}
		logMsg("", " %s %s %s", tag, numTag, s)
	}

	pickedFile := subs[index-1]
	for _, f := range reader.File {
		if f.Name == pickedFile {
			rc, _ := f.Open()
			content, _ := io.ReadAll(rc)
			rc.Close()
			return content, pickedFile, nil
		}
	}
	return nil, "", fmt.Errorf("selected subtitle file not found in ZIP")
}

func uploadSubtitle(content []byte, pickedFile string, tvHost string) error {
	urlSub := fmt.Sprintf("http://%s/sub/%s", appConfig.ProxyHost, url.PathEscape(pickedFile))
	urlNotify := fmt.Sprintf("%s/action?do=refresh&type=subtitle&path=%s", tvHost, url.QueryEscape(urlSub))

	logMsg("", "Upload: %s -> %s", pickedFile, urlSub)

	client := newTermuxDNSBypassHTTPClient(20 * time.Second)
	req, _ := http.NewRequest("POST", urlSub, bytes.NewReader(content))
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("X-File-Name", url.PathEscape(pickedFile))

	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("upload failed: %v", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode >= 400 {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 200))
		if len(body) > 0 {
			return fmt.Errorf("upload failed: status %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
		}
		return fmt.Errorf("upload failed: status %d", resp.StatusCode)
	}

	logMsg("", "Notify %s", tvHost)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	req, _ = http.NewRequestWithContext(ctx, "GET", urlNotify, nil)
	notifyResp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("notify failed: %v", err)
	}
	defer notifyResp.Body.Close()
	if notifyResp.StatusCode >= 400 {
		return fmt.Errorf("notify failed: status %d", notifyResp.StatusCode)
	}
	return nil
}
