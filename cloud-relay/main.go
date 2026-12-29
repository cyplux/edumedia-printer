package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"
)

const (
	relayVersion   = "2.1.0"
	maxBodyBytes   = 32 << 20 // 32 MiB (Cloud Run HTTP/1.1 request limit)
	pollTimeout    = 25 * time.Second
	jobWaitTimeout = 50 * time.Second
	pcOnlineWindow = 75 * time.Second
)

type RegisterRequest struct {
	Code     string   `json:"code"`
	Hostname string   `json:"hostname"`
	Printers []string `json:"printers"`
}

type ClientPrintRequest struct {
	Code      string   `json:"code"`
	Printer   string   `json:"printer"`
	Paper     string   `json:"paper"`
	Landscape bool     `json:"landscape"`
	Copies    int      `json:"copies"`
	Pages     []string `json:"pages"`
}

type ClientTestRequest struct {
	Code    string `json:"code"`
	Printer string `json:"printer"`
}

type RelayJob struct {
	ID        string   `json:"id"`
	Type      string   `json:"type"` // "print" or "test"
	Printer   string   `json:"printer"`
	Paper     string   `json:"paper,omitempty"`
	Landscape bool     `json:"landscape,omitempty"`
	Copies    int      `json:"copies,omitempty"`
	Pages     []string `json:"pages,omitempty"`
}

type JobResult struct {
	JobID   string `json:"jobId"`
	OK      bool   `json:"ok"`
	Message string `json:"message,omitempty"`
	Error   string `json:"error,omitempty"`
}

type pcSession struct {
	code     string
	hostname string
	printers []string
	lastSeen time.Time
	jobsCh   chan RelayJob
}

type RelayStore struct {
	mu       sync.Mutex
	sessions map[string]*pcSession
	waiters  map[string]chan JobResult
}

func NewRelayStore() *RelayStore {
	return &RelayStore{
		sessions: make(map[string]*pcSession),
		waiters:  make(map[string]chan JobResult),
	}
}

func normalizeCode(code string) string {
	c := strings.ToUpper(strings.TrimSpace(code))
	c = strings.ReplaceAll(c, " ", "")
	return c
}

func randomID() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func (s *RelayStore) Register(code, hostname string, printers []string) *pcSession {
	norm := normalizeCode(code)
	s.mu.Lock()
	defer s.mu.Unlock()
	sess, ok := s.sessions[norm]
	if !ok {
		sess = &pcSession{
			code:   norm,
			jobsCh: make(chan RelayJob, 8),
		}
		s.sessions[norm] = sess
	}
	sess.hostname = hostname
	sess.printers = append([]string(nil), printers...)
	sess.lastSeen = time.Now()
	return sess
}

func (s *RelayStore) TouchAndGetSession(code string) *pcSession {
	norm := normalizeCode(code)
	s.mu.Lock()
	defer s.mu.Unlock()
	sess, ok := s.sessions[norm]
	if !ok {
		sess = &pcSession{
			code:   norm,
			jobsCh: make(chan RelayJob, 8),
		}
		s.sessions[norm] = sess
	}
	sess.lastSeen = time.Now()
	return sess
}

func (s *RelayStore) GetClientView(code string) (hostname string, printers []string, online bool, found bool) {
	norm := normalizeCode(code)
	s.mu.Lock()
	defer s.mu.Unlock()
	sess, ok := s.sessions[norm]
	if !ok {
		return "", nil, false, false
	}
	return sess.hostname, append([]string(nil), sess.printers...), time.Since(sess.lastSeen) <= pcOnlineWindow, true
}

func (s *RelayStore) EnqueueJob(code string, job RelayJob) (chan JobResult, error) {
	norm := normalizeCode(code)
	s.mu.Lock()
	sess, ok := s.sessions[norm]
	if !ok || time.Since(sess.lastSeen) > pcOnlineWindow {
		s.mu.Unlock()
		return nil, fmt.Errorf("PC dengan kode %s sedang offline. Pastikan EdumediaPrintServer aktif di PC Windows.", norm)
	}
	waitCh := make(chan JobResult, 1)
	s.waiters[job.ID] = waitCh
	s.mu.Unlock()

	select {
	case sess.jobsCh <- job:
		return waitCh, nil
	default:
		s.DeleteWaiter(job.ID)
		return nil, fmt.Errorf("antrean cetak di PC penuh, coba lagi sebentar")
	}
}

func (s *RelayStore) CompleteJob(res JobResult) {
	s.mu.Lock()
	waitCh, ok := s.waiters[res.JobID]
	if ok {
		delete(s.waiters, res.JobID)
	}
	s.mu.Unlock()
	if ok {
		select {
		case waitCh <- res:
		default:
		}
	}
}

func (s *RelayStore) DeleteWaiter(jobID string) {
	s.mu.Lock()
	delete(s.waiters, jobID)
	s.mu.Unlock()
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func newRelayHandler(store *RelayStore) http.Handler {
	mux := http.NewServeMux()

	health := func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":      true,
			"service": "edumedia-cloud-relay",
			"version": relayVersion,
		})
	}
	mux.HandleFunc("/", health)
	mux.HandleFunc("/health", health)

	mux.HandleFunc("/api/pc/register", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "Method not allowed"})
			return
		}
		var req RegisterRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Invalid JSON"})
			return
		}
		code := normalizeCode(req.Code)
		if len(code) < 4 {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Kode PC minimal 4 karakter"})
			return
		}
		store.Register(code, req.Hostname, req.Printers)
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "code": code})
	})

	mux.HandleFunc("/api/pc/poll", func(w http.ResponseWriter, r *http.Request) {
		code := normalizeCode(r.URL.Query().Get("code"))
		if len(code) < 4 {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Kode PC tidak valid"})
			return
		}
		sess := store.TouchAndGetSession(code)

		timer := time.NewTimer(pollTimeout)
		defer timer.Stop()

		select {
		case job := <-sess.jobsCh:
			writeJSON(w, http.StatusOK, job)
		case <-timer.C:
			w.WriteHeader(http.StatusNoContent)
		case <-r.Context().Done():
			return
		}
	})

	mux.HandleFunc("/api/pc/result", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "Method not allowed"})
			return
		}
		var res JobResult
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&res); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Invalid JSON"})
			return
		}
		store.CompleteJob(res)
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	mux.HandleFunc("/api/client/printers", func(w http.ResponseWriter, r *http.Request) {
		code := normalizeCode(r.URL.Query().Get("code"))
		if len(code) < 4 {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Masukkan Kode PC (contoh: EDU-4829)"})
			return
		}
		hostname, printers, online, found := store.GetClientView(code)
		if !found || !online {
			writeJSON(w, http.StatusNotFound, map[string]any{
				"ok":    false,
				"error": fmt.Sprintf("PC dengan kode %s tidak ditemukan atau sedang offline. Pastikan EdumediaPrintServer-win64.exe aktif di PC.", code),
			})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":       true,
			"code":     code,
			"hostname": hostname,
			"printers": printers,
		})
	})

	mux.HandleFunc("/api/client/test", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "Method not allowed"})
			return
		}
		var req ClientTestRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Format permintaan tidak valid"})
			return
		}
		job := RelayJob{
			ID:      randomID(),
			Type:    "test",
			Printer: req.Printer,
		}
		dispatchAndWait(w, r, store, req.Code, job, 25*time.Second)
	})

	mux.HandleFunc("/api/client/print", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "Method not allowed"})
			return
		}
		var req ClientPrintRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes)).Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Format permintaan cetak tidak valid"})
			return
		}
		if len(req.Pages) == 0 {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Halaman cetak kosong"})
			return
		}
		if req.Paper == "" {
			req.Paper = "A4"
		}
		if req.Copies < 1 {
			req.Copies = 1
		}
		job := RelayJob{
			ID:        randomID(),
			Type:      "print",
			Printer:   req.Printer,
			Paper:     req.Paper,
			Landscape: req.Landscape,
			Copies:    req.Copies,
			Pages:     req.Pages,
		}
		dispatchAndWait(w, r, store, req.Code, job, jobWaitTimeout)
	})

	return mux
}

func dispatchAndWait(w http.ResponseWriter, r *http.Request, store *RelayStore, code string, job RelayJob, timeout time.Duration) {
	waitCh, err := store.EnqueueJob(code, job)
	if err != nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": err.Error()})
		return
	}

	timer := time.NewTimer(timeout)
	defer timer.Stop()

	select {
	case res := <-waitCh:
		if res.OK {
			writeJSON(w, http.StatusOK, map[string]any{"ok": true, "message": res.Message})
		} else {
			writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": res.Error})
		}
	case <-timer.C:
		store.DeleteWaiter(job.ID)
		writeJSON(w, http.StatusGatewayTimeout, map[string]any{"ok": false, "error": "PC tidak merespons tepat waktu. Cek jendela EdumediaPrintServer di PC."})
	case <-r.Context().Done():
		store.DeleteWaiter(job.ID)
	}
}

func main() {
	port := os.Getenv("PORT")
	if port == "" {
		port = "8080"
	}
	store := NewRelayStore()
	srv := &http.Server{
		Addr:              ":" + port,
		Handler:           newRelayHandler(store),
		ReadHeaderTimeout: 15 * time.Second,
	}
	log.Printf("Edumedia Cloud Relay v%s listening on :%s", relayVersion, port)
	log.Fatal(srv.ListenAndServe())
}
