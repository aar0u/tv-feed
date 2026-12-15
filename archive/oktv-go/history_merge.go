package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
)

type histRow struct {
	raw  json.RawMessage // kept verbatim: opening/ending hold C.TIME_UNSET, which float64 cannot represent
	id   string          // "siteKey@@@vodId": the FongMi key without its per-device config id
	time int64           // createTime, ms
}

func parseHistory(s string) ([]histRow, error) {
	var raws []json.RawMessage
	if err := json.Unmarshal([]byte(s), &raws); err != nil {
		return nil, err
	}
	rows := make([]histRow, 0, len(raws))
	for _, r := range raws {
		var h struct {
			Key        string      `json:"key"`
			CreateTime json.Number `json:"createTime"`
		}
		dec := json.NewDecoder(bytes.NewReader(r))
		dec.UseNumber()
		if dec.Decode(&h) != nil {
			continue
		}
		parts := strings.Split(h.Key, "@@@")
		if len(parts) < 2 || parts[0] == "" || parts[1] == "" {
			continue
		}
		t, _ := h.CreateTime.Int64()
		rows = append(rows, histRow{raw: r, id: parts[0] + "@@@" + parts[1], time: t})
	}
	return rows, nil
}

// mergeHistory merges a fresh capture into the stored history instead of replacing it.
// FongMi exports only its newest rows (new FongMi: LIMIT 60; some builds also a 60-day window), so the
// capture is authoritative only from its oldest row on: a stored row missing from it is dropped (deleted
// on the device) when it is at least as new as the oldest captured row, and kept (possibly cut by the
// export) when it is older. A deletion older than every captured row therefore stays; nothing is dropped
// on a guess. For a row on both sides the newer createTime wins. Assumes the device received the stored
// history before (push, then pull); otherwise rows only other devices had would be read as deleted.
func mergeHistory(stored, captured string) (merged string, kept, dropped int, err error) {
	got, err := parseHistory(captured)
	if err != nil {
		return "", 0, 0, fmt.Errorf("captured history: %v", err)
	}
	old, err := parseHistory(stored)
	if err != nil {
		return "", 0, 0, fmt.Errorf("stored history: %v", err)
	}
	if len(got) == 0 {
		return "", 0, 0, fmt.Errorf("captured history is empty")
	}
	cutoff := got[0].time
	for _, r := range got {
		if r.time < cutoff {
			cutoff = r.time
		}
	}
	out := append([]histRow(nil), got...)
	pos := make(map[string]int, len(out))
	for i, r := range out {
		pos[r.id] = i
	}
	for _, r := range old {
		if i, ok := pos[r.id]; ok {
			if r.time > out[i].time {
				out[i] = r
			}
			continue
		}
		if r.time < cutoff {
			out = append(out, r)
			pos[r.id] = len(out) - 1
			kept++
		} else {
			dropped++
		}
	}
	sort.SliceStable(out, func(a, b int) bool { return out[a].time > out[b].time })
	var b bytes.Buffer
	b.WriteByte('[')
	for i, r := range out {
		if i > 0 {
			b.WriteByte(',')
		}
		b.Write(r.raw)
	}
	b.WriteByte(']')
	return b.String(), kept, dropped, nil
}

// sameConfigURL reports whether two FongMi config JSONs point at the same config URL (trailing "/" ignored).
func sameConfigURL(a, b string) bool {
	var x, y struct {
		URL string `json:"url"`
	}
	if json.Unmarshal([]byte(a), &x) != nil || json.Unmarshal([]byte(b), &y) != nil {
		return false
	}
	norm := func(s string) string { return strings.TrimRight(strings.TrimSpace(s), "/") }
	return norm(x.URL) != "" && norm(x.URL) == norm(y.URL)
}
