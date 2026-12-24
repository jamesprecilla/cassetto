// Cassetto: serve una cartella (/files) via HTTP, per la pagina web e per l'app Android.
package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"mime"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	_ "time/tzdata"
	"unicode/utf8"
)

const (
	trash       = ".cestino"
	trashDays   = 30
	trashLayout = "20060102-150405"
	tmpPrefix   = ".upload-"
	nameMax     = 255 // byte, il limite dei dischi più comuni
)

//go:embed index.html
var page []byte

type server struct {
	root     *os.Root // ogni accesso passa da qui: non si può uscire dalla cartella, nemmeno con un symlink
	password [32]byte
	apk      string
	office   string        // indirizzo del container che converte i documenti
	mu       sync.Mutex    // "nome libero" + rename devono essere un'operazione sola
	wrong    chan struct{} // le password sbagliate aspettano in fila: provarne tante insieme non serve
}

type item struct {
	Name     string `json:"name"`
	Dir      bool   `json:"dir"`
	Size     int64  `json:"size"`
	Modified int64  `json:"modified"` // millisecondi
}

type httpError struct {
	code int
	msg  string
}

func (e httpError) Error() string { return e.msg }

func main() {
	if len(os.Args) > 1 && os.Args[1] == "office" {
		officeMain()
		return
	}
	password := os.Getenv("CASSETTO_PASSWORD")
	if len(password) < 8 {
		log.Fatal("CASSETTO_PASSWORD manca o è troppo corta")
	}
	root, err := os.OpenRoot("/files")
	if err != nil {
		log.Fatal(err)
	}
	s := newServer(root, password, "/app/cassetto.apk")
	if err := s.writable(); err != nil {
		log.Println("attenzione: qui non posso scrivere, controlla CASSETTO_USER e i permessi della cartella:", err)
	}
	s.sweep()
	go func() {
		for range time.Tick(24 * time.Hour) {
			s.emptyTrash(time.Now())
		}
	}()
	srv := &http.Server{Addr: ":8098", Handler: s.handler(), ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 2 * time.Minute}
	// Quando il container si ferma, i caricamenti in corso hanno qualche secondo per finire (Docker ne concede 10).
	stop, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer cancel()
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		<-stop.Done()
		limit, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		srv.Shutdown(limit)
	}()
	log.Println("Cassetto in ascolto su", srv.Addr)
	if err := srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
	<-finished
}

func newServer(root *os.Root, password, apk string) *server {
	return &server{root: root, password: sha256.Sum256([]byte(password)), apk: apk, office: "http://office:8099", wrong: make(chan struct{}, 1)}
}

func (s *server) handler() http.Handler {
	private := http.NewServeMux()
	private.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
		w.Write(page)
	})
	private.HandleFunc("GET /api/list", wrap(s.list))
	private.HandleFunc("GET /api/file", wrap(s.file))
	private.HandleFunc("GET /api/preview", wrap(s.preview))
	private.HandleFunc("POST /api/upload", wrap(s.upload))
	private.HandleFunc("POST /api/folder", wrap(s.folder))
	private.HandleFunc("POST /api/move", wrap(s.move))
	private.HandleFunc("DELETE /api/file", wrap(s.remove))

	public := http.NewServeMux()
	public.Handle("/", s.auth(private))
	// L'installazione dell'app dal telefono: solo codice, niente dati, quindi senza password.
	public.HandleFunc("GET /app", func(w http.ResponseWriter, r *http.Request) {
		if _, err := os.Stat(s.apk); err != nil {
			http.Error(w, "L'app non è ancora stata pubblicata su questo server", 404)
			return
		}
		w.Header().Set("Content-Type", "application/vnd.android.package-archive")
		w.Header().Set("Content-Disposition", `attachment; filename="cassetto.apk"`)
		http.ServeFile(w, r, s.apk)
	})
	return public
}

func (s *server) auth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, given, _ := r.BasicAuth()
		sum := sha256.Sum256([]byte(given))
		if subtle.ConstantTimeCompare(sum[:], s.password[:]) != 1 {
			if given != "" {
				select {
				case s.wrong <- struct{}{}:
					time.Sleep(500 * time.Millisecond)
					<-s.wrong
				case <-r.Context().Done():
					return
				}
			}
			w.Header().Set("WWW-Authenticate", `Basic realm="Cassetto", charset="UTF-8"`)
			fail(w, httpError{401, "Password sbagliata"})
			return
		}
		// Il browser manda la password da solo anche se la richiesta parte da un altro sito;
		// un header personalizzato invece un altro sito non lo può aggiungere.
		if r.Method != "GET" && r.Method != "HEAD" && r.Header.Get("X-Cassetto") == "" {
			fail(w, httpError{403, "Richiesta non valida"})
			return
		}
		next.ServeHTTP(w, r)
	})
}

func wrap(h func(http.ResponseWriter, *http.Request) error) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if err := h(w, r); err != nil {
			fail(w, err)
		}
	}
}

func fail(w http.ResponseWriter, err error) {
	var he httpError
	switch {
	case errors.As(err, &he):
	case errors.Is(err, fs.ErrNotExist):
		he = httpError{404, "Non esiste più"}
	case errors.Is(err, fs.ErrExist):
		he = httpError{409, "Esiste già"}
	case errors.Is(err, syscall.ENAMETOOLONG):
		he = httpError{400, "Nome troppo lungo"}
	case errors.Is(err, syscall.ENOSPC), errors.Is(err, syscall.EDQUOT):
		log.Println("errore:", err)
		he = httpError{507, "Lo spazio sul server è finito"}
	case errors.Is(err, fs.ErrPermission):
		log.Println("errore:", err)
		he = httpError{403, "Il server non ha il permesso di farlo"}
	default:
		log.Println("errore:", err)
		he = httpError{500, "Errore del server"}
	}
	reply(w, he.code, map[string]string{"error": he.msg})
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

// clean controlla un percorso relativo. I nomi che iniziano con un punto (quindi anche
// "..", il cestino e i caricamenti a metà) non sono raggiungibili.
func clean(p string) (string, error) {
	p = strings.Trim(p, "/")
	if p == "" {
		return ".", nil
	}
	for _, part := range strings.Split(p, "/") {
		if part == "" || part[0] == '.' || strings.ContainsRune(part, 0) {
			return "", httpError{400, "Nome non valido"}
		}
	}
	return p, nil
}

// target è come clean, ma non accetta la cartella principale.
func target(p string) (string, error) {
	p, err := clean(p)
	if err == nil && p == "." {
		err = httpError{400, "Manca il nome"}
	}
	return p, err
}

func (s *server) list(w http.ResponseWriter, r *http.Request) error {
	dir, err := clean(r.FormValue("path"))
	if err != nil {
		return err
	}
	f, err := s.root.Open(dir)
	if err != nil {
		return err
	}
	defer f.Close()
	if st, err := f.Stat(); err != nil {
		return err
	} else if !st.IsDir() {
		return httpError{400, "Non è una cartella"}
	}
	entries, err := f.ReadDir(-1)
	if err != nil {
		return err
	}
	items := []item{}
	for _, e := range entries {
		if e.Name()[0] == '.' {
			continue
		}
		st, err := s.root.Stat(path.Join(dir, e.Name()))
		if err != nil {
			continue // sparito nel frattempo, o symlink che porta fuori
		}
		it := item{Name: e.Name(), Dir: st.IsDir(), Modified: st.ModTime().UnixMilli()}
		if !it.Dir {
			it.Size = st.Size()
		}
		items = append(items, it)
	}
	sort.Slice(items, func(i, j int) bool { // cartelle per nome, poi file dal più recente
		a, b := items[i], items[j]
		if a.Dir != b.Dir {
			return a.Dir
		}
		if !a.Dir && a.Modified != b.Modified {
			return a.Modified > b.Modified
		}
		return strings.ToLower(a.Name) < strings.ToLower(b.Name)
	})
	reply(w, 200, map[string]any{"items": items})
	return nil
}

var types = map[string]string{
	".md": "text/plain", ".txt": "text/plain", ".log": "text/plain", ".csv": "text/plain", ".json": "text/plain",
	".yml": "text/plain", ".yaml": "text/plain", ".sql": "text/plain", ".sh": "text/plain", ".py": "text/plain",
	".mp4": "video/mp4", ".m4v": "video/mp4", ".mov": "video/quicktime", ".webm": "video/webm", ".mkv": "video/x-matroska",
	".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".wav": "audio/wav", ".ogg": "audio/ogg", ".opus": "audio/ogg",
	".heic": "image/heic", ".jpeg": "image/jpeg", ".jpg": "image/jpeg",
}

func (s *server) file(w http.ResponseWriter, r *http.Request) error {
	p, err := target(r.FormValue("path"))
	if err != nil {
		return err
	}
	f, err := s.root.Open(p)
	if err != nil {
		return err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return err
	}
	if !st.Mode().IsRegular() {
		return httpError{400, "Non è un file"}
	}
	ext := strings.ToLower(path.Ext(p))
	ctype := types[ext]
	if ctype == "" {
		ctype = mime.TypeByExtension(ext)
	}
	if ctype == "" {
		ctype = "application/octet-stream"
	}
	if ctype == "text/plain" {
		ctype += "; charset=utf-8"
	}
	h := w.Header()
	h.Set("Content-Type", ctype)
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Cache-Control", "private, no-cache")
	if strings.Contains(ctype, "html") || strings.Contains(ctype, "xml") {
		// Una pagina salvata qui dentro non deve poter usare la sessione di Cassetto.
		h.Set("Content-Security-Policy", "sandbox allow-scripts")
	}
	disposition := "inline"
	if r.FormValue("download") != "" {
		disposition = "attachment"
	}
	h.Set("Content-Disposition", disposition+"; filename*=UTF-8''"+url.PathEscape(path.Base(p)))
	http.ServeContent(w, r, "", st.ModTime(), f)
	return nil
}

// upload riceve il file come corpo grezzo della richiesta e lo scrive a flusso, senza tenerlo in memoria.
func (s *server) upload(w http.ResponseWriter, r *http.Request) error {
	q := r.URL.Query()
	dir, err := clean(q.Get("path"))
	if err != nil {
		return err
	}
	name := q.Get("name")
	if _, err := target(name); err != nil || strings.Contains(name, "/") {
		return httpError{400, "Nome non valido"}
	}
	if st, err := s.root.Stat(dir); err != nil {
		return err
	} else if !st.IsDir() {
		return httpError{400, "Non è una cartella"}
	}
	id := make([]byte, 8)
	rand.Read(id)
	tmp := path.Join(dir, tmpPrefix+hex.EncodeToString(id))
	f, err := s.root.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return err
	}
	defer s.root.Remove(tmp) // dopo il rename non trova più niente
	_, err = io.Copy(f, r.Body)
	if err == nil {
		err = f.Sync() // chi carica può cancellare l'originale: prima di dire "fatto" il file dev'essere sul disco
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return fmt.Errorf("caricamento di %q: %w", name, err)
	}
	if ms, err := strconv.ParseInt(q.Get("modified"), 10, 64); err == nil && ms > 0 {
		t := time.UnixMilli(ms)
		s.root.Chtimes(tmp, t, t)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	dest := s.free(path.Join(dir, name))
	if err := s.root.Rename(tmp, dest); err != nil {
		return err
	}
	reply(w, 201, map[string]string{"name": path.Base(dest)})
	return nil
}

// free restituisce p, o "p (1)", "p (2)"... se il nome è già preso.
func (s *server) free(p string) string {
	ext := path.Ext(p)
	base := strings.TrimSuffix(p, ext)
	for i, try := 1, p; ; i++ {
		if _, err := s.root.Lstat(try); errors.Is(err, fs.ErrNotExist) {
			return try
		} else if err != nil {
			return try // il rename dirà cosa non va
		}
		try = fmt.Sprintf("%s (%d)%s", base, i, ext)
	}
}

func (s *server) folder(w http.ResponseWriter, r *http.Request) error {
	p, err := target(r.URL.Query().Get("path"))
	if err != nil {
		return err
	}
	if err := s.root.Mkdir(p, 0o755); err != nil {
		return err
	}
	reply(w, 201, map[string]string{"name": path.Base(p)})
	return nil
}

func (s *server) move(w http.ResponseWriter, r *http.Request) error {
	from, err := target(r.URL.Query().Get("from"))
	if err != nil {
		return err
	}
	to, err := target(r.URL.Query().Get("to"))
	if err != nil {
		return err
	}
	if strings.HasPrefix(to+"/", from+"/") && to != from {
		return httpError{400, "Una cartella non può andare dentro se stessa"}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	src, err := s.root.Lstat(from)
	if err != nil {
		return err
	}
	// Su un disco Mac "foto" e "Foto" sono lo stesso file: cambiare solo le maiuscole è permesso.
	if dst, err := s.root.Lstat(to); err == nil && !os.SameFile(src, dst) {
		return httpError{409, "Esiste già"}
	}
	if err := s.root.Rename(from, to); err != nil {
		return err
	}
	reply(w, 200, map[string]string{"name": path.Base(to)})
	return nil
}

// remove sposta nel cestino; i file ci restano trashDays giorni.
func (s *server) remove(w http.ResponseWriter, r *http.Request) error {
	p, err := target(r.URL.Query().Get("path"))
	if err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, err := s.root.Lstat(p); err != nil {
		return err
	}
	if err := s.root.Mkdir(trash, 0o755); err != nil && !errors.Is(err, fs.ErrExist) {
		return err
	}
	dest := s.free(path.Join(trash, trashName(time.Now(), path.Base(p))))
	if err := s.root.Rename(p, dest); err != nil {
		return err
	}
	s.emptyTrash(time.Now())
	reply(w, 200, map[string]bool{"ok": true})
	return nil
}

// trashName mette la data davanti al nome, accorciandolo se insieme non ci stanno (resta posto anche per " (1)").
func trashName(now time.Time, name string) string {
	stamp := now.Format(trashLayout) + " "
	room := nameMax - len(stamp) - 8
	if len(name) <= room {
		return stamp + name
	}
	ext := path.Ext(name)
	if len(ext) > 20 {
		ext = ""
	}
	cut := room - len(ext)
	for !utf8.RuneStart(name[cut]) {
		cut--
	}
	return stamp + name[:cut] + ext
}

// emptyTrash cancella solo le voci che ha creato remove, riconosciute dalla data nel nome.
func (s *server) emptyTrash(now time.Time) {
	entries, err := fs.ReadDir(s.root.FS(), trash)
	if err != nil {
		return
	}
	for _, e := range entries {
		stamp, _, _ := strings.Cut(e.Name(), " ")
		if t, err := time.ParseInLocation(trashLayout, stamp, time.Local); err == nil && now.Sub(t) > trashDays*24*time.Hour {
			if err := s.root.RemoveAll(path.Join(trash, e.Name())); err != nil {
				log.Println("cestino:", err)
			}
		}
	}
}

func (s *server) writable() error {
	f, err := s.root.OpenFile(tmpPrefix+"prova", os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	f.Close()
	return s.root.Remove(tmpPrefix + "prova")
}

// sweep, all'avvio, toglie i caricamenti rimasti a metà e il cestino scaduto.
func (s *server) sweep() {
	fs.WalkDir(s.root.FS(), ".", func(p string, d fs.DirEntry, err error) error {
		if err == nil && d.Type().IsRegular() && strings.HasPrefix(d.Name(), tmpPrefix) {
			s.root.Remove(p)
		}
		return nil
	})
	s.emptyTrash(time.Now())
}
