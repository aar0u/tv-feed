package main

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

func row(vod string, cid int, t int64) string {
	return fmt.Sprintf(`{"key":"s@@@%s@@@%d","vodName":"%s","createTime":%d}`, vod, cid, vod, t)
}

// A full capture (60 rows, as new FongMi's LIMIT 60 export): stored rows older than its oldest row were
// cut by the export and stay; stored rows newer than that but missing were deleted on the device and go.
func TestMergeKeepsCutDropsDeleted(t *testing.T) {
	now := time.Now().UnixMilli()
	var got []string
	for i := 0; i < 60; i++ {
		got = append(got, row(fmt.Sprintf("new%d", i), 2, now-int64(i)*3600e3))
	}
	oldest := now - 59*3600e3
	stored := "[" + row("cut", 1, oldest-1) + "," + row("deleted", 1, oldest+1000) + "]"
	merged, kept, dropped, err := mergeHistory(stored, "["+strings.Join(got, ",")+"]")
	if err != nil || kept != 1 || dropped != 1 {
		t.Fatalf("kept=%d dropped=%d err=%v", kept, dropped, err)
	}
	if !strings.Contains(merged, `s@@@cut@@@`) || strings.Contains(merged, `s@@@deleted@@@`) {
		t.Fatalf("wrong rows kept: %s", merged)
	}
}

// An empty capture has no cutoff: refuse instead of reading every stored row as deleted.
func TestMergeRejectsEmptyCapture(t *testing.T) {
	if _, _, _, err := mergeHistory("["+row("a", 1, 1)+"]", "[]"); err == nil {
		t.Fatal("empty capture accepted")
	}
}
