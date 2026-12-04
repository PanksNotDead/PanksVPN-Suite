package sub

import (
	"bufio"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/mhsanaei/3x-ui/v3/internal/config"
	"github.com/mhsanaei/3x-ui/v3/internal/database/model"
)

// PanksVPN: подписка без главного сервера.
//
// В файле panks-peers.txt (рядом с базой панели, обычно /etc/x-ui) по одному
// на строку перечислены адреса подписок соседних серверов, например
//   https://finland.example.com:2096/sub/
// Для каждого клиента панель добавляет к своим ссылкам ссылки соседей:
// GET <адрес><subId>?panks_local=1 — сосед отвечает только своими ссылками.
// Ответы кэшируются (external_subscription.go): если сосед недоступен,
// подписка всё равно отдаётся, а пользователь может взять её с любого сервера.

const panksPeersFileName = "panks-peers.txt"

var panksPeers struct {
	sync.Mutex
	modTime time.Time
	size    int64
	urls    []string
}

func panksPeersPath() string {
	return filepath.Join(config.GetDBFolderPath(), panksPeersFileName)
}

// loadPanksPeerURLs читает файл соседей; перечитывает только при изменении.
func loadPanksPeerURLs() []string {
	info, err := os.Stat(panksPeersPath())
	panksPeers.Lock()
	defer panksPeers.Unlock()
	if err != nil {
		panksPeers.urls, panksPeers.modTime, panksPeers.size = nil, time.Time{}, 0
		return nil
	}
	if info.ModTime().Equal(panksPeers.modTime) && info.Size() == panksPeers.size {
		return panksPeers.urls
	}
	f, err := os.Open(panksPeersPath())
	if err != nil {
		return panksPeers.urls
	}
	defer f.Close()
	panksPeers.urls = parsePanksPeerURLs(f)
	panksPeers.modTime, panksPeers.size = info.ModTime(), info.Size()
	return panksPeers.urls
}

func parsePanksPeerURLs(r interface{ Read([]byte) (int, error) }) []string {
	var out []string
	seen := map[string]bool{}
	scanner := bufio.NewScanner(r)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		u, err := url.Parse(line)
		if err != nil || u.Scheme != "https" || u.Host == "" || u.RawQuery != "" || u.Fragment != "" {
			continue
		}
		if !strings.HasSuffix(u.Path, "/") {
			u.Path += "/"
		}
		norm := u.String()
		if !seen[norm] {
			seen[norm] = true
			out = append(out, norm)
		}
		if len(out) >= 32 {
			break
		}
	}
	return out
}

// panksPeerEntries — ссылки соседних серверов для клиента. Неактивному
// клиенту (выключен или истёк срок) ссылки соседей не добавляются.
func panksPeerEntries(subId string, recs []model.ClientRecord) []externalLinkEntry {
	peers := loadPanksPeerURLs()
	if len(peers) == 0 || len(recs) == 0 {
		return nil
	}
	now := time.Now().UnixMilli()
	active := false
	email := recs[0].Email
	for _, rec := range recs {
		if rec.Enable && (rec.ExpiryTime <= 0 || rec.ExpiryTime > now) {
			active = true
			email = rec.Email
			break
		}
	}
	out := make([]externalLinkEntry, 0, len(peers))
	for _, peer := range peers {
		out = append(out, externalLinkEntry{
			Kind:   model.ExternalLinkKindSubscription,
			Value:  peer + url.PathEscape(subId) + "?panks_local=1",
			Email:  email,
			Enable: active,
			Active: active,
		})
	}
	return out
}

// PanksPeerURLs возвращает текущий список соседей (для API админки).
func PanksPeerURLs() []string {
	urls := loadPanksPeerURLs()
	out := make([]string, len(urls))
	copy(out, urls)
	return out
}

// SavePanksPeerURLs перезаписывает список соседей. Адреса проверяются так же,
// как при чтении файла: принимаются только https без query и fragment.
func SavePanksPeerURLs(urls []string) ([]string, error) {
	clean := parsePanksPeerURLs(strings.NewReader(strings.Join(urls, "\n")))
	var b strings.Builder
	b.WriteString("# PanksVPN: подписки соседних серверов (меняется из админки)\n")
	for _, u := range clean {
		b.WriteString(u)
		b.WriteByte('\n')
	}
	path := panksPeersPath()
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, []byte(b.String()), 0o644); err != nil {
		return nil, err
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return nil, err
	}
	return clean, nil
}
