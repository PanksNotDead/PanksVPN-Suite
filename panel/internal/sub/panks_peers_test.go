package sub

import (
	"strings"
	"testing"

	"github.com/mhsanaei/3x-ui/v3/internal/database/model"
)

func TestParsePanksPeerURLs(t *testing.T) {
	in := "# соседи\nhttps://fi.example.com:2096/sub/\nhttp://insecure.example.com/sub/\nhttps://pl.example.com/sub\nhttps://fi.example.com:2096/sub/\nhttps://bad.example.com/sub/?x=1\n"
	got := parsePanksPeerURLs(strings.NewReader(in))
	want := []string{"https://fi.example.com:2096/sub/", "https://pl.example.com/sub/"}
	if len(got) != len(want) || got[0] != want[0] || got[1] != want[1] {
		t.Fatalf("peers = %v, want %v", got, want)
	}
}

func TestPanksPeerEntriesInactiveClient(t *testing.T) {
	panksPeers.Lock()
	panksPeers.urls = nil
	panksPeers.Unlock()
	if entries := panksPeerEntries("abc", []model.ClientRecord{{Email: "a", Enable: true}}); entries != nil {
		t.Fatalf("no peers file must give no entries, got %v", entries)
	}
}
