package main

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

const (
	appVersion      = "2.1.0"
	defaultPort     = 9191
	discoveryPort   = 9192
	discoverMagic   = "EDUMEDIA_DISCOVER"
	defaultRelayURL = "https://edumedia-print-relay-844943267140.asia-south1.run.app"
	maxBodyBytes    = 40 << 20 // 40 MB max for multi-page high-res PNGs
)

type HealthResponse struct {
	OK       bool     `json:"ok"`
	Hostname string   `json:"hostname"`
	Version  string   `json:"version"`
	Port     int      `json:"port"`
	Printers []string `json:"printers"`
}

type PrintersResponse struct {
	Hostname string   `json:"hostname"`
	Printers []string `json:"printers"`
}

type PrintRequest struct {
	Printer   string   `json:"printer"`
	Paper     string   `json:"paper"`     // "A4", "A5", "LETTER"
	Landscape bool     `json:"landscape"` // true for landscape (e.g. A5 landscape)
	Copies    int      `json:"copies"`
	Pages     []string `json:"pages"` // base64-encoded PNG images
}

type TestPrintRequest struct {
	Printer string `json:"printer"`
}

type APIResponse struct {
	OK      bool   `json:"ok"`
	Message string `json:"message,omitempty"`
	Error   string `json:"error,omitempty"`
}

type RelayRegisterRequest struct {
	Code     string   `json:"code"`
	Hostname string   `json:"hostname"`
	Printers []string `json:"printers"`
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

type RelayJobResult struct {
	JobID   string `json:"jobId"`
	OK      bool   `json:"ok"`
	Message string `json:"message,omitempty"`
	Error   string `json:"error,omitempty"`
}

// PrinterBackend abstracts OS printer calls so unit tests can mock them on Linux.
type PrinterBackend interface {
	ListPrinters() ([]string, error)
	PrintImages(printerName string, imagePaths []string, paper string, landscape bool, copies int) error
	PrintTestPage(printerName string) error
}

type WindowsPrinterBackend struct{}

func (w WindowsPrinterBackend) ListPrinters() ([]string, error) {
	ps := `Add-Type -AssemblyName System.Drawing; ` +
		`$list = [System.Drawing.Printing.PrinterSettings]::InstalledPrinters | ForEach-Object { $_ }; ` +
		`ConvertTo-Json -InputObject @($list) -Compress`
	out, err := runPowerShell(ps)
	if err != nil {
		return nil, fmt.Errorf("gagal membaca daftar printer Windows: %w (%s)", err, out)
	}
	trimmed := strings.TrimSpace(out)
	if trimmed == "" || trimmed == "null" {
		return []string{}, nil
	}
	var printers []string
	if err := json.Unmarshal([]byte(trimmed), &printers); err != nil {
		var single string
		if err2 := json.Unmarshal([]byte(trimmed), &single); err2 == nil && single != "" {
			return []string{single}, nil
		}
		return nil, fmt.Errorf("gagal mem-parsing daftar printer: %w", err)
	}
	return printers, nil
}

func (w WindowsPrinterBackend) PrintImages(printerName string, imagePaths []string, paper string, landscape bool, copies int) error {
	if len(imagePaths) == 0 {
		return fmt.Errorf("tidak ada halaman untuk dicetak")
	}
	if copies < 1 {
		copies = 1
	}

	pathsJSON, _ := json.Marshal(imagePaths)
	ps := fmt.Sprintf(`
Add-Type -AssemblyName System.Drawing
$files = ConvertFrom-Json '%s'
$printerName = '%s'
$paperTarget = '%s'
$isLandscape = $%t
$copies = %d

$doc = New-Object System.Drawing.Printing.PrintDocument
$doc.PrinterSettings.PrinterName = $printerName
if (-not $doc.PrinterSettings.IsValid) {
    throw "Printer '$printerName' tidak ditemukan di Windows."
}
$doc.PrinterSettings.Copies = [int16]$copies
$doc.DefaultPageSettings.Landscape = $isLandscape
$doc.PrintController = New-Object System.Drawing.Printing.StandardPrintController

foreach ($psize in $doc.PrinterSettings.PaperSizes) {
    if ($paperTarget -eq 'A5' -and $psize.Kind -eq [System.Drawing.Printing.PaperKind]::A5) {
        $doc.DefaultPageSettings.PaperSize = $psize
        break
    }
    if ($paperTarget -eq 'A4' -and $psize.Kind -eq [System.Drawing.Printing.PaperKind]::A4) {
        $doc.DefaultPageSettings.PaperSize = $psize
        break
    }
    if ($paperTarget -eq 'LETTER' -and $psize.Kind -eq [System.Drawing.Printing.PaperKind]::Letter) {
        $doc.DefaultPageSettings.PaperSize = $psize
        break
    }
}

$script:pageIdx = 0
$doc.add_PrintPage({
    param($sender, $e)
    $imgPath = $files[$script:pageIdx]
    $img = [System.Drawing.Image]::FromFile($imgPath)
    try {
        $bounds = $e.PageBounds
        $scaleX = $bounds.Width / $img.Width
        $scaleY = $bounds.Height / $img.Height
        $scale = [Math]::Min($scaleX, $scaleY)
        $drawW = [int]($img.Width * $scale)
        $drawH = [int]($img.Height * $scale)
        $offsetX = $bounds.Left + [int](($bounds.Width - $drawW) / 2)
        $offsetY = $bounds.Top + [int](($bounds.Height - $drawH) / 2)
        $e.Graphics.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
        $e.Graphics.DrawImage($img, $offsetX, $offsetY, $drawW, $drawH)
    } finally {
        $img.Dispose()
    }
    $script:pageIdx++
    $e.HasMorePages = ($script:pageIdx -lt $files.Count)
})

$doc.Print()
$doc.Dispose()
`, escapePS(string(pathsJSON)), escapePS(printerName), escapePS(strings.ToUpper(paper)), landscape, copies)

	out, err := runPowerShell(ps)
	if err != nil {
		return fmt.Errorf("gagal mencetak ke %s: %w (%s)", printerName, err, strings.TrimSpace(out))
	}
	return nil
}

func (w WindowsPrinterBackend) PrintTestPage(printerName string) error {
	ps := fmt.Sprintf(`
Add-Type -AssemblyName System.Drawing
$printerName = '%s'
$doc = New-Object System.Drawing.Printing.PrintDocument
$doc.PrinterSettings.PrinterName = $printerName
if (-not $doc.PrinterSettings.IsValid) {
    throw "Printer '$printerName' tidak ditemukan di Windows."
}
$doc.PrintController = New-Object System.Drawing.Printing.StandardPrintController
$doc.add_PrintPage({
    param($sender, $e)
    $titleFont = New-Object System.Drawing.Font("Segoe UI", 18, [System.Drawing.FontStyle]::Bold)
    $bodyFont = New-Object System.Drawing.Font("Segoe UI", 12)
    $brush = [System.Drawing.Brushes]::Black
    $e.Graphics.DrawString("EDUMEDIA PRINTER", $titleFont, $brush, 60, 60)
    $e.Graphics.DrawString("Tes Cetak Jaringan PC Berhasil!", $bodyFont, $brush, 60, 105)
    $e.Graphics.DrawString("Printer: $printerName", $bodyFont, $brush, 60, 135)
    $e.Graphics.DrawString("Status : Siap menerima cetak dari HP Android (Chrome)", $bodyFont, $brush, 60, 165)
    $e.Graphics.DrawString("Gratis & Tanpa Watermark", $bodyFont, $brush, 60, 195)
    $titleFont.Dispose()
    $bodyFont.Dispose()
    $e.HasMorePages = $false
})
$doc.Print()
$doc.Dispose()
`, escapePS(printerName))

	out, err := runPowerShell(ps)
	if err != nil {
		return fmt.Errorf("gagal tes cetak ke %s: %w (%s)", printerName, err, strings.TrimSpace(out))
	}
	return nil
}

func escapePS(s string) string {
	return strings.ReplaceAll(s, "'", "''")
}

func runPowerShell(script string) (string, error) {
	if runtime.GOOS != "windows" {
		return "", fmt.Errorf("Windows printing hanya berjalan di OS Windows")
	}
	cmd := exec.Command("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script)
	bytes, err := cmd.CombinedOutput()
	return string(bytes), err
}

func executePrintPages(backend PrinterBackend, printer, paper string, landscape bool, copies int, pages []string) error {
	if strings.TrimSpace(printer) == "" {
		return fmt.Errorf("nama printer wajib diisi")
	}
	if len(pages) == 0 {
		return fmt.Errorf("halaman cetak kosong")
	}
	if paper == "" {
		paper = "A4"
	}
	if copies < 1 {
		copies = 1
	}

	tmpDir, err := os.MkdirTemp("", "edumedia-print-*")
	if err != nil {
		return fmt.Errorf("gagal membuat folder sementara")
	}
	defer os.RemoveAll(tmpDir)

	imagePaths := make([]string, 0, len(pages))
	for idx, b64 := range pages {
		raw, err := base64.StdEncoding.DecodeString(b64)
		if err != nil {
			return fmt.Errorf("gambar halaman %d tidak valid", idx+1)
		}
		filePath := filepath.Join(tmpDir, fmt.Sprintf("page_%03d.png", idx+1))
		if err := os.WriteFile(filePath, raw, 0600); err != nil {
			return fmt.Errorf("gagal menyimpan halaman sementara")
		}
		imagePaths = append(imagePaths, filePath)
	}

	log.Printf("[PRINT] Printer=%q Paper=%s Landscape=%v Copies=%d Pages=%d",
		printer, paper, landscape, copies, len(imagePaths))
	return backend.PrintImages(printer, imagePaths, paper, landscape, copies)
}

func newHTTPHandler(backend PrinterBackend, port int) http.Handler {
	mux := http.NewServeMux()

	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		hostname, _ := os.Hostname()
		printers, _ := backend.ListPrinters()
		writeJSON(w, http.StatusOK, HealthResponse{
			OK:       true,
			Hostname: hostname,
			Version:  appVersion,
			Port:     port,
			Printers: printers,
		})
	})

	mux.HandleFunc("/printers", func(w http.ResponseWriter, r *http.Request) {
		hostname, _ := os.Hostname()
		printers, err := backend.ListPrinters()
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, APIResponse{OK: false, Error: err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, PrintersResponse{
			Hostname: hostname,
			Printers: printers,
		})
	})

	mux.HandleFunc("/test", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, APIResponse{OK: false, Error: "Method not allowed"})
			return
		}
		var req TestPrintRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, APIResponse{OK: false, Error: "Format JSON tidak valid"})
			return
		}
		if strings.TrimSpace(req.Printer) == "" {
			writeJSON(w, http.StatusBadRequest, APIResponse{OK: false, Error: "Nama printer wajib diisi"})
			return
		}
		log.Printf("[TEST] Mencetak halaman tes ke: %s", req.Printer)
		if err := backend.PrintTestPage(req.Printer); err != nil {
			log.Printf("[ERROR] Tes cetak gagal: %v", err)
			writeJSON(w, http.StatusInternalServerError, APIResponse{OK: false, Error: err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, APIResponse{OK: true, Message: "Tes cetak terkirim ke " + req.Printer})
	})

	mux.HandleFunc("/print", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, APIResponse{OK: false, Error: "Method not allowed"})
			return
		}
		var req PrintRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes)).Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, APIResponse{OK: false, Error: "Format permintaan cetak tidak valid: " + err.Error()})
			return
		}
		if err := executePrintPages(backend, req.Printer, req.Paper, req.Landscape, req.Copies, req.Pages); err != nil {
			log.Printf("[ERROR] Cetak gagal: %v", err)
			writeJSON(w, http.StatusInternalServerError, APIResponse{OK: false, Error: err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, APIResponse{OK: true, Message: "Berhasil dicetak ke " + req.Printer})
	})

	return mux
}

// loadOrCreatePairCode keeps the same friendly code (e.g. EDU-4829) across restarts.
func loadOrCreatePairCode() string {
	exePath, err := os.Executable()
	codeFile := "edumedia-code.txt"
	if err == nil {
		codeFile = filepath.Join(filepath.Dir(exePath), "edumedia-code.txt")
	}
	if data, err := os.ReadFile(codeFile); err == nil {
		existing := strings.ToUpper(strings.TrimSpace(string(data)))
		if len(existing) >= 4 {
			return existing
		}
	}
	n, _ := rand.Int(rand.Reader, big.NewInt(9000))
	code := fmt.Sprintf("EDU-%04d", 1000+n.Int64())
	_ = os.WriteFile(codeFile, []byte(code+"\n"), 0600)
	return code
}

func startCloudRelayLoop(backend PrinterBackend, relayURL, code string) {
	baseURL := strings.TrimRight(strings.TrimSpace(relayURL), "/")
	if baseURL == "" {
		return
	}
	regClient := &http.Client{Timeout: 12 * time.Second}
	pollClient := &http.Client{Timeout: 35 * time.Second}

	registerOnce := func() error {
		hostname, _ := os.Hostname()
		printers, _ := backend.ListPrinters()
		payload, _ := json.Marshal(RelayRegisterRequest{
			Code:     code,
			Hostname: hostname,
			Printers: printers,
		})
		resp, err := regClient.Post(baseURL+"/api/pc/register", "application/json", bytes.NewReader(payload))
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return fmt.Errorf("HTTP %d", resp.StatusCode)
		}
		return nil
	}

	sendResult := func(res RelayJobResult) {
		payload, _ := json.Marshal(res)
		resp, err := regClient.Post(baseURL+"/api/pc/result", "application/json", bytes.NewReader(payload))
		if err == nil {
			resp.Body.Close()
		}
	}

	go func() {
		lastRegister := time.Time{}
		connectedLogged := false

		for {
			if time.Since(lastRegister) > 45*time.Second {
				if err := registerOnce(); err != nil {
					log.Printf("[CLOUD] Gagal mendaftar ke Cloud Relay (%v), mencoba lagi 5 detik...", err)
					connectedLogged = false
					time.Sleep(5 * time.Second)
					continue
				}
				lastRegister = time.Now()
				if !connectedLogged {
					log.Printf("[CLOUD] Terhubung ke Edumedia Cloud Relay! Siap menerima cetak dengan Kode: %s", code)
					connectedLogged = true
				}
			}

			pollURL := fmt.Sprintf("%s/api/pc/poll?code=%s", baseURL, url.QueryEscape(code))
			resp, err := pollClient.Get(pollURL)
			if err != nil {
				log.Printf("[CLOUD] Koneksi terputus sementara (%v), menyambung ulang...", err)
				connectedLogged = false
				lastRegister = time.Time{}
				time.Sleep(3 * time.Second)
				continue
			}

			if resp.StatusCode == http.StatusNoContent {
				resp.Body.Close()
				continue
			}
			if resp.StatusCode != http.StatusOK {
				resp.Body.Close()
				lastRegister = time.Time{}
				time.Sleep(3 * time.Second)
				continue
			}

			var job RelayJob
			decErr := json.NewDecoder(resp.Body).Decode(&job)
			resp.Body.Close()
			if decErr != nil {
				continue
			}

			switch job.Type {
			case "test":
				log.Printf("[CLOUD TEST] Mencetak halaman tes ke: %s", job.Printer)
				if err := backend.PrintTestPage(job.Printer); err != nil {
					log.Printf("[ERROR] Cloud tes cetak gagal: %v", err)
					sendResult(RelayJobResult{JobID: job.ID, OK: false, Error: err.Error()})
				} else {
					sendResult(RelayJobResult{JobID: job.ID, OK: true, Message: "Tes cetak terkirim ke " + job.Printer})
				}
			case "print":
				if err := executePrintPages(backend, job.Printer, job.Paper, job.Landscape, job.Copies, job.Pages); err != nil {
					log.Printf("[ERROR] Cloud cetak gagal: %v", err)
					sendResult(RelayJobResult{JobID: job.ID, OK: false, Error: err.Error()})
				} else {
					sendResult(RelayJobResult{JobID: job.ID, OK: true, Message: "Berhasil dicetak ke " + job.Printer})
				}
			}
		}
	}()
}

func startUDPDiscovery(backend PrinterBackend, httpPort int) {
	addr := net.UDPAddr{IP: net.IPv4zero, Port: discoveryPort}
	conn, err := net.ListenUDP("udp4", &addr)
	if err != nil {
		return
	}
	go func() {
		defer conn.Close()
		buf := make([]byte, 512)
		for {
			n, remote, err := conn.ReadFromUDP(buf)
			if err != nil {
				continue
			}
			msg := strings.TrimSpace(string(buf[:n]))
			if msg == discoverMagic {
				hostname, _ := os.Hostname()
				printers, _ := backend.ListPrinters()
				resp, _ := json.Marshal(HealthResponse{
					OK:       true,
					Hostname: hostname,
					Version:  appVersion,
					Port:     httpPort,
					Printers: printers,
				})
				_, _ = conn.WriteToUDP(resp, remote)
			}
		}
	}()
}

func localIPv4Addresses() []string {
	var ips []string
	ifaces, err := net.Interfaces()
	if err != nil {
		return ips
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			if ipNet, ok := a.(*net.IPNet); ok {
				if ip4 := ipNet.IP.To4(); ip4 != nil && !ip4.IsLoopback() {
					ips = append(ips, ip4.String())
				}
			}
		}
	}
	return ips
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func listenWithFallback(preferredPort int) (net.Listener, int, error) {
	candidates := []int{preferredPort, 9195, 8191, 8091, 18080, 29191}
	var lastErr error
	for _, p := range candidates {
		ln, err := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", p))
		if err == nil {
			return ln, p, nil
		}
		lastErr = err
	}
	return nil, 0, lastErr
}

func waitBeforeExit() {
	fmt.Println("\nTekan ENTER untuk menutup jendela ini...")
	var dummy string
	_, _ = fmt.Scanln(&dummy)
}

func main() {
	defer func() {
		if r := recover(); r != nil {
			fmt.Printf("\n[ERROR FATAL] %v\n", r)
			waitBeforeExit()
		}
	}()

	portFlag := flag.Int("port", defaultPort, "Port HTTP lokal")
	relayFlag := flag.String("relay", defaultRelayURL, "URL Edumedia Cloud Relay")
	codeFlag := flag.String("code", "", "Kode PC kustom (opsional)")
	flag.Parse()

	backend := WindowsPrinterBackend{}
	pairCode := strings.ToUpper(strings.TrimSpace(*codeFlag))
	if pairCode == "" {
		pairCode = loadOrCreatePairCode()
	}

	fmt.Println("====================================================")
	fmt.Printf("  EDUMEDIA PRINT SERVER v%s (Cloud + LAN)\n", appVersion)
	fmt.Println("  Gratis & Tanpa Watermark")
	fmt.Println("====================================================")
	fmt.Println()
	fmt.Printf("  >>> KODE PC ANDA :  %s  <<<\n", pairCode)
	fmt.Println("  Masukkan kode ini di aplikasi Edumedia Printer HP")
	fmt.Println("  (Bisa cetak walau router LAN Isolation / beda WiFi!)")
	fmt.Println()

	startCloudRelayLoop(backend, *relayFlag, pairCode)

	ln, activePort, err := listenWithFallback(*portFlag)
	if err != nil {
		log.Printf("[INFO] Server LAN lokal dilewati (%v), mode Cloud Relay tetap aktif.", err)
	} else {
		startUDPDiscovery(backend, activePort)
		ips := localIPv4Addresses()
		if len(ips) > 0 {
			fmt.Printf("Alamat LAN lokal (opsional): %s:%d\n", ips[0], activePort)
		}
	}

	if printers, err := backend.ListPrinters(); err == nil && len(printers) > 0 {
		fmt.Println("\nPrinter Windows yang terdeteksi:")
		for _, p := range printers {
			fmt.Printf("  - %s\n", p)
		}
	} else if err != nil {
		fmt.Printf("\nInfo daftar printer: %v\n", err)
	}

	fmt.Println("\nBiarkan jendela ini tetap terbuka (cukup minimize) saat mencetak dari HP.")
	fmt.Println("----------------------------------------------------")

	if ln != nil {
		srv := &http.Server{
			Handler:           newHTTPHandler(backend, activePort),
			ReadHeaderTimeout: 15 * time.Second,
		}
		if err := srv.Serve(ln); err != nil {
			fmt.Printf("\n[ERROR] Server lokal berhenti: %v\n", err)
			waitBeforeExit()
		}
	} else {
		// Keep running in Cloud Relay-only mode
		select {}
	}
}
