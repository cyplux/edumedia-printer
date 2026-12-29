package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

type mockBackend struct {
	printers      []string
	lastPrinter   string
	lastPaper     string
	lastLandscape bool
	lastCopies    int
	lastPageCount int
	testedPrinter string
}

func (m *mockBackend) ListPrinters() ([]string, error) {
	return m.printers, nil
}

func (m *mockBackend) PrintImages(printerName string, imagePaths []string, paper string, landscape bool, copies int) error {
	m.lastPrinter = printerName
	m.lastPaper = paper
	m.lastLandscape = landscape
	m.lastCopies = copies
	m.lastPageCount = len(imagePaths)
	return nil
}

func (m *mockBackend) PrintTestPage(printerName string) error {
	m.testedPrinter = printerName
	return nil
}

func TestPrintersEndpoint(t *testing.T) {
	mock := &mockBackend{printers: []string{"EPSON L120 Series", "Microsoft Print to PDF"}}
	handler := newHTTPHandler(mock, 9191)

	req := httptest.NewRequest(http.MethodGet, "/printers", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	var resp PrintersResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("invalid json: %v", err)
	}
	if len(resp.Printers) != 2 || resp.Printers[0] != "EPSON L120 Series" {
		t.Fatalf("unexpected printers: %+v", resp.Printers)
	}
}

func TestPrintEndpoint(t *testing.T) {
	mock := &mockBackend{printers: []string{"EPSON L120 Series"}}
	handler := newHTTPHandler(mock, 9191)

	payload := PrintRequest{
		Printer:   "EPSON L120 Series",
		Paper:     "A5",
		Landscape: true,
		Copies:    2,
		Pages:     []string{base64.StdEncoding.EncodeToString([]byte("fake-png-bytes"))},
	}
	body, _ := json.Marshal(payload)

	req := httptest.NewRequest(http.MethodPost, "/print", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
	}
	if mock.lastPrinter != "EPSON L120 Series" || mock.lastPaper != "A5" || !mock.lastLandscape || mock.lastCopies != 2 || mock.lastPageCount != 1 {
		t.Fatalf("unexpected print call: %+v", mock)
	}
}

func TestTestPrintEndpoint(t *testing.T) {
	mock := &mockBackend{printers: []string{"EPSON L120 Series"}}
	handler := newHTTPHandler(mock, 9191)

	body, _ := json.Marshal(TestPrintRequest{Printer: "EPSON L120 Series"})
	req := httptest.NewRequest(http.MethodPost, "/test", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", rec.Code)
	}
	if mock.testedPrinter != "EPSON L120 Series" {
		t.Fatalf("expected testedPrinter EPSON L120 Series, got %s", mock.testedPrinter)
	}
}
