package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"time"
)

// Le anteprime dei file che il telefono non sa leggere da solo. La conversione (LibreOffice,
// ImageMagick e libsndfile) gira in un container a parte, senza accesso ai file, alla password e a internet:
// riceve un documento e restituisce il risultato.

const (
	previewMax     = 150 << 20
	convertTimeout = 90 * time.Second
	profile        = "/tmp/profile" // le impostazioni di LibreOffice
)

var previewKinds = map[string]string{}

func init() {
	for kind, exts := range map[string]string{
		"pdf":    "doc docx docm dot dotx odt ott rtf ppt pptx pptm pps ppsx potx odp",
		"sheets": "xls xlsx xlsm xlsb xltx ods",
		"image":  "tif tiff psd heic heif avif dng cr2 cr3 crw nef nrw arw sr2 orf rw2 raf pef srw ico",
		"audio":  "aif aiff aifc caf",
	} {
		for _, e := range strings.Fields(exts) {
			previewKinds[e] = kind
		}
	}
}

func extension(p string) string {
	return strings.ToLower(strings.TrimPrefix(filepath.Ext(p), "."))
}

// preview: documenti e presentazioni diventano PDF, i fogli di calcolo JSON (nome e CSV di ogni foglio), le immagini JPEG, l'audio WAV.
func (s *server) preview(w http.ResponseWriter, r *http.Request) error {
	p, err := target(r.FormValue("path"))
	if err != nil {
		return err
	}
	ext := extension(p)
	if previewKinds[ext] == "" {
		return httpError{415, "Nessuna anteprima per questo tipo di file"}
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
	if st.Size() > previewMax {
		return httpError{413, "File troppo grande per l'anteprima"}
	}
	req, err := http.NewRequestWithContext(r.Context(), "POST", s.office+"/?ext="+url.QueryEscape(ext), f)
	if err != nil {
		return err
	}
	req.ContentLength = st.Size()
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		log.Println("anteprima:", err)
		return httpError{502, "Anteprima non disponibile"}
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return httpError{422, "Non riesco a leggere questo file"}
	}
	w.Header().Set("Content-Type", res.Header.Get("Content-Type"))
	w.Header().Set("Cache-Control", "no-store")
	if res.ContentLength >= 0 {
		w.Header().Set("Content-Length", fmt.Sprint(res.ContentLength))
	}
	io.Copy(w, res.Body)
	return nil
}

type sheet struct {
	Name string `json:"name"`
	CSV  string `json:"csv"`
}

func officeMain() {
	turn := make(chan struct{}, 1) // una conversione alla volta: LibreOffice usa molta memoria
	http.HandleFunc("POST /", func(w http.ResponseWriter, r *http.Request) {
		select {
		case turn <- struct{}{}:
			defer func() { <-turn }()
		case <-r.Context().Done():
			return
		}
		start := time.Now()
		ext := r.URL.Query().Get("ext")
		ctype, data, err := convert(r.Context(), ext, r.Body)
		if err != nil {
			log.Println(ext, "errore:", err)
			http.Error(w, "conversione non riuscita", 422)
			return
		}
		log.Println(ext, "convertito in", time.Since(start).Round(time.Millisecond))
		w.Header().Set("Content-Type", ctype)
		w.Header().Set("Content-Length", fmt.Sprint(len(data)))
		w.Write(data)
	})
	log.Fatal((&http.Server{Addr: ":8099", ReadHeaderTimeout: 10 * time.Second}).ListenAndServe())
}

func convert(ctx context.Context, ext string, body io.Reader) (string, []byte, error) {
	kind := previewKinds[ext]
	if kind == "" {
		return "", nil, errors.New("tipo sconosciuto")
	}
	dir, err := os.MkdirTemp("", "conv-")
	if err != nil {
		return "", nil, err
	}
	defer os.RemoveAll(dir)
	in, out := filepath.Join(dir, "doc."+ext), filepath.Join(dir, "out")
	f, err := os.Create(in)
	if err != nil {
		return "", nil, err
	}
	_, err = io.Copy(f, io.LimitReader(body, previewMax))
	if cerr := f.Close(); err != nil || cerr != nil {
		return "", nil, errors.Join(err, cerr)
	}
	soffice := func(format string) error {
		err := run(ctx, "soffice", "-env:UserInstallation=file://"+profile, "--headless", "--norestore", "--nologo", "--convert-to", format, "--outdir", out, in)
		if err != nil {
			os.RemoveAll(profile) // interrotto a metà può restare bloccato: la prossima volta si rifà
		}
		return err
	}
	switch kind {
	case "pdf":
		if err := soffice("pdf"); err != nil {
			return "", nil, err
		}
		data, err := os.ReadFile(filepath.Join(out, "doc.pdf"))
		return "application/pdf", data, err
	case "sheets":
		// CSV in UTF-8, valori come si vedono nel foglio, un file per ogni foglio (-1)
		if err := soffice("csv:Text - txt - csv (StarCalc):44,34,76,1,,0,false,true,false,false,false,-1"); err != nil {
			return "", nil, err
		}
		sheets, err := readSheets(out)
		if err != nil {
			return "", nil, err
		}
		var b bytes.Buffer
		err = json.NewEncoder(&b).Encode(map[string]any{"sheets": sheets})
		return "application/json", b.Bytes(), err
	case "audio":
		wav := filepath.Join(dir, "out.wav")
		if err := run(ctx, "sndfile-convert", "-pcm16", in, wav); err != nil {
			return "", nil, err
		}
		data, err := os.ReadFile(wav)
		return "audio/wav", data, err
	default:
		jpg := filepath.Join(dir, "out.jpg")
		// [0]: la prima pagina di un TIFF, l'immagine già composta di un PSD
		if err := run(ctx, "magick", in+"[0]", "-auto-orient", "-resize", "4096x4096>", "-background", "white", "-flatten", "-quality", "90", jpg); err != nil {
			return "", nil, err
		}
		data, err := os.ReadFile(jpg)
		return "image/jpeg", data, err
	}
}

// readSheets legge i file "doc-<nome del foglio>.csv", nell'ordine in cui LibreOffice li ha scritti.
func readSheets(dir string) ([]sheet, error) {
	files, _ := filepath.Glob(filepath.Join(dir, "doc-*.csv"))
	if len(files) == 0 {
		return nil, errors.New("nessun foglio")
	}
	written := func(p string) int64 {
		st, err := os.Stat(p)
		if err != nil {
			return 0
		}
		return st.ModTime().UnixNano()
	}
	sort.SliceStable(files, func(i, j int) bool { return written(files[i]) < written(files[j]) })
	sheets := []sheet{}
	for _, p := range files {
		data, err := os.ReadFile(p)
		if err != nil {
			return nil, err
		}
		name := strings.TrimSuffix(strings.TrimPrefix(filepath.Base(p), "doc-"), ".csv")
		sheets = append(sheets, sheet{name, string(data)})
	}
	return sheets, nil
}

func run(ctx context.Context, name string, args ...string) error {
	ctx, cancel := context.WithTimeout(ctx, convertTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	// soffice avvia altri processi: allo scadere del tempo si chiude tutto il gruppo.
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL) }
	cmd.WaitDelay = 2 * time.Second
	if out, err := cmd.CombinedOutput(); err != nil {
		return fmt.Errorf("%s: %w: %.500s", name, err, out)
	}
	return nil
}
