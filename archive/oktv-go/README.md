# OKTV Go reference

This is the legacy Go implementation from `dotfiles/oktv` at `398b6fefc66f698da4cf01df31334cf8966ce1f7`. It is a standalone Go 1.21 module, not part of the TV Feed APK or JAR builds. The original HTML is included because the Go web server embeds `static/`. Duplicate icons and the legacy web manifest are not archived; TV Feed keeps the current copies under `assets/`. Local network, subscription, and proxy defaults in `tv.go` are replaced with documentation-only addresses. No runtime credentials or device backups are included.

- `tv.go`: CLI, LAN discovery, history capture and restore, and subtitle download and upload.
- `web.go` and `static/`: the legacy OKTV web interface and API.
- `history_merge.go` and `history_merge_test.go`: deletion inference within the export window.
- `upstash.go` and `termux_dns_http.go`: cloud storage and the Termux DNS workaround.

From this directory, run `go test ./...` or `bash build.sh native`. Use an isolated Upstash database when trying the binary: it uses the same `oktv:*` keys as TV Feed. The `web` command listens on port `8080`; history callbacks use port `9979`. Provide `upstashURL` and `upstashToken` in an untracked `runtime.json` beside the binary, and set the search URL, proxy, and capture subscription as needed. `IP_PFIX` overrides the discovery prefix.

If porting back to Go, use this as a protocol reference, not as the current behavior specification. TV Feed saves `runtime.json` from the browser, maintains a single shared history across subscription URLs, and restores under the target device's active configuration. The archived Go implementation predates those changes.
