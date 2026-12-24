package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/iotest"
	"time"
	"unicode/utf8"
)

func setup(t *testing.T) (string, func(method, path, body string) (int, string)) {
	dir := t.TempDir()
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(newServer(root, "segretissima", filepath.Join(dir, "x.apk")).handler())
	t.Cleanup(func() { srv.Close(); root.Close() })
	return dir, func(method, path, body string) (int, string) {
		t.Helper()
		req, _ := http.NewRequest(method, srv.URL+path, strings.NewReader(body))
		req.SetBasicAuth("x", "segretissima")
		req.Header.Set("X-Cassetto", "1")
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return res.StatusCode, string(b)
	}
}

func want(t *testing.T, what string, got, expected int) {
	t.Helper()
	if got != expected {
		t.Errorf("%s: %d, atteso %d", what, got, expected)
	}
}

func TestFlow(t *testing.T) {
	dir, do := setup(t)
	c, _ := do("POST", "/api/folder?path=Foto", "")
	want(t, "cartella", c, 201)
	c, _ = do("POST", "/api/folder?path=Foto", "")
	want(t, "cartella doppia", c, 409)
	c, _ = do("POST", "/api/upload?path=Foto&name="+url.QueryEscape("è già.txt")+"&modified=1700000000000", "ciao")
	want(t, "upload", c, 201)
	c, b := do("POST", "/api/upload?path=Foto&name="+url.QueryEscape("è già.txt"), "bis")
	want(t, "upload stesso nome", c, 201)
	if !strings.Contains(b, "è già (1).txt") {
		t.Error("nome doppio:", b)
	}
	c, b = do("GET", "/api/list?path=Foto", "")
	want(t, "lista", c, 200)
	var l struct{ Items []item }
	json.Unmarshal([]byte(b), &l)
	if len(l.Items) != 2 || l.Items[1].Name != "è già.txt" || l.Items[1].Size != 4 || l.Items[1].Modified != 1700000000000 {
		t.Error("lista:", b)
	}
	c, b = do("GET", "/api/file?path="+url.QueryEscape("Foto/è già.txt"), "")
	if c != 200 || b != "ciao" {
		t.Error("lettura:", c, b)
	}
	c, _ = do("POST", "/api/move?from="+url.QueryEscape("Foto/è già.txt")+"&to="+url.QueryEscape("Foto/è già (1).txt"), "")
	want(t, "move su esistente", c, 409)
	c, _ = do("POST", "/api/move?from="+url.QueryEscape("Foto/è già.txt")+"&to=a.txt", "")
	want(t, "move", c, 200)
	c, _ = do("POST", "/api/move?from=Foto&to=Foto/dentro", "")
	want(t, "cartella in se stessa", c, 400)
	c, _ = do("DELETE", "/api/file?path=Foto", "")
	want(t, "elimina", c, 200)
	kept, _ := filepath.Glob(filepath.Join(dir, trash, "* Foto", "*"))
	if len(kept) != 1 {
		t.Error("il cestino deve contenere la cartella:", kept)
	}
	if _, b = do("GET", "/api/list", ""); strings.Contains(b, trash) || !strings.Contains(b, "a.txt") {
		t.Error("lista finale:", b)
	}
}

func TestClosed(t *testing.T) {
	dir, do := setup(t)
	outside := t.TempDir()
	os.WriteFile(filepath.Join(outside, "segreto"), []byte("no"), 0o644)
	os.Symlink(outside, filepath.Join(dir, "link"))
	os.Mkdir(filepath.Join(dir, trash), 0o755)
	for _, p := range []string{"../segreto", "a/../../segreto", ".cestino", "a//b", "%00"} {
		c, _ := do("GET", "/api/list?path="+p, "")
		want(t, p, c, 400)
	}
	if c, b := do("GET", "/api/file?path=link/segreto", ""); c == 200 {
		t.Error("il symlink esce dalla cartella:", b)
	}
	for _, n := range []string{"", "../x", ".x", "a/b"} {
		c, _ := do("POST", "/api/upload?name="+url.QueryEscape(n), "x")
		want(t, "upload "+n, c, 400)
	}
	c, _ := do("DELETE", "/api/file?path=", "")
	want(t, "elimina tutto", c, 400)
}

func TestAuth(t *testing.T) {
	root, _ := os.OpenRoot(t.TempDir())
	h := newServer(root, "segretissima", "").handler()
	try := func(method, pass, header string) int {
		r := httptest.NewRequest(method, "/api/folder?path=x", nil)
		if method == "GET" {
			r = httptest.NewRequest(method, "/api/list", nil)
		}
		if pass != "" {
			r.SetBasicAuth("x", pass)
		}
		if header != "" {
			r.Header.Set("X-Cassetto", header)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w.Code
	}
	want(t, "senza password", try("GET", "", ""), 401)
	want(t, "password sbagliata", try("GET", "boh", ""), 401)
	want(t, "giusta", try("GET", "segretissima", ""), 200)
	want(t, "scrittura da un altro sito", try("POST", "segretissima", ""), 403)
	want(t, "scrittura", try("POST", "segretissima", "1"), 201)
}

func TestLongNames(t *testing.T) {
	dir, do := setup(t)
	long := strings.Repeat("è", 125) + ".txt" // 254 byte: con la data davanti non ci starebbe
	c, _ := do("POST", "/api/upload?name="+url.QueryEscape(long), "ciao")
	want(t, "upload", c, 201)
	c, _ = do("DELETE", "/api/file?path="+url.QueryEscape(long), "")
	want(t, "elimina", c, 200)
	kept, _ := filepath.Glob(filepath.Join(dir, trash, "*.txt"))
	if len(kept) != 1 || len(filepath.Base(kept[0])) > nameMax || !utf8.ValidString(kept[0]) {
		t.Error("cestino:", kept)
	}
	c, _ = do("POST", "/api/upload?name="+strings.Repeat("a", 300), "ciao")
	want(t, "nome troppo lungo", c, 400)
	if left, _ := filepath.Glob(filepath.Join(dir, ".upload-*")); len(left) != 0 {
		t.Error("caricamento rimasto a metà:", left)
	}
}

func TestInterruptedUpload(t *testing.T) {
	dir := t.TempDir()
	root, _ := os.OpenRoot(dir)
	r := httptest.NewRequest("POST", "/api/upload?name=a.txt", io.MultiReader(strings.NewReader("met"), iotest.ErrReader(io.ErrUnexpectedEOF)))
	r.SetBasicAuth("x", "segretissima")
	r.Header.Set("X-Cassetto", "1")
	w := httptest.NewRecorder()
	newServer(root, "segretissima", "").handler().ServeHTTP(w, r)
	want(t, "interrotto", w.Code, 500)
	if left, _ := os.ReadDir(dir); len(left) != 0 {
		t.Error("non deve restare niente:", left)
	}
}

func TestApp(t *testing.T) {
	dir, _ := setup(t)
	root, _ := os.OpenRoot(dir)
	apk := filepath.Join(dir, "x.apk")
	get := func() *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		newServer(root, "segretissima", apk).handler().ServeHTTP(w, httptest.NewRequest("GET", "/app", nil))
		return w
	}
	if w := get(); w.Code != 404 || w.Header().Get("Content-Disposition") != "" {
		t.Error("senza app:", w.Code, w.Header())
	}
	os.WriteFile(apk, []byte("apk"), 0o644)
	if w := get(); w.Code != 200 || w.Body.String() != "apk" {
		t.Error("app:", w.Code, w.Body)
	}
}

func TestSweep(t *testing.T) {
	dir := t.TempDir()
	root, _ := os.OpenRoot(dir)
	old := time.Now().AddDate(0, 0, -31).Format(trashLayout) + " vecchio"
	recent := time.Now().AddDate(0, 0, -5).Format(trashLayout) + " recente"
	for _, p := range []string{trash + "/" + old + "/f", trash + "/" + recent, trash + "/mio", "a/" + tmpPrefix + "1", "a/b"} {
		os.MkdirAll(filepath.Dir(filepath.Join(dir, p)), 0o755)
		os.WriteFile(filepath.Join(dir, p), nil, 0o644)
	}
	newServer(root, "segretissima", "").sweep()
	for p, keep := range map[string]bool{trash + "/" + old: false, trash + "/" + recent: true, trash + "/mio": true, "a/" + tmpPrefix + "1": false, "a/b": true} {
		if _, err := os.Stat(filepath.Join(dir, p)); (err == nil) != keep {
			t.Errorf("%s: presente=%v, atteso %v", p, err == nil, keep)
		}
	}
}

func TestPreview(t *testing.T) {
	dir := t.TempDir()
	root, _ := os.OpenRoot(dir)
	os.WriteFile(filepath.Join(dir, "a.DOCX"), []byte("doc"), 0o644)
	os.WriteFile(filepath.Join(dir, "rotto.xlsx"), []byte("x"), 0o644)
	os.WriteFile(filepath.Join(dir, "b.bin"), nil, 0o644)
	office := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("ext") != "docx" {
			w.WriteHeader(422)
			return
		}
		b, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/pdf")
		w.Write(append([]byte("pdf di "), b...))
	}))
	s := newServer(root, "segretissima", "")
	s.office = office.URL
	get := func(p string) (int, string) {
		r := httptest.NewRequest("GET", "/api/preview?path="+p, nil)
		r.SetBasicAuth("x", "segretissima")
		w := httptest.NewRecorder()
		s.handler().ServeHTTP(w, r)
		return w.Code, w.Body.String()
	}
	if c, b := get("a.DOCX"); c != 200 || b != "pdf di doc" {
		t.Error("anteprima:", c, b)
	}
	for p, code := range map[string]int{"rotto.xlsx": 422, "b.bin": 415, "manca.docx": 404, "../a.docx": 400} {
		c, _ := get(p)
		want(t, p, c, code)
	}
	office.Close()
	c, _ := get("a.DOCX")
	want(t, "container spento", c, 502)
}

func TestReadSheets(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	for i, n := range []string{"Zeta", "Alfa-1", "è.csv"} {
		p := filepath.Join(dir, "doc-"+n+".csv")
		os.WriteFile(p, []byte(n), 0o644)
		os.Chtimes(p, now, now.Add(time.Duration(i)*time.Millisecond))
	}
	got, err := readSheets(dir)
	if err != nil || len(got) != 3 || got[0].Name != "Zeta" || got[1].Name != "Alfa-1" || got[2].Name != "è.csv" {
		t.Error(got, err)
	}
}
