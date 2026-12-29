package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestRelayEndToEndPrintFlow(t *testing.T) {
	store := NewRelayStore()
	srv := httptest.NewServer(newRelayHandler(store))
	defer srv.Close()

	// 1. PC registers
	regBody, _ := json.Marshal(RegisterRequest{
		Code:     "EDU-1234",
		Hostname: "EDUMEDIA-PC",
		Printers: []string{"EPSON L120 Series"},
	})
	resp, err := http.Post(srv.URL+"/api/pc/register", "application/json", bytes.NewReader(regBody))
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("register failed: %v %v", err, resp)
	}
	resp.Body.Close()

	// 2. Client lists printers
	resp, err = http.Get(srv.URL + "/api/client/printers?code=edu-1234")
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("client printers failed: %v", err)
	}
	var listResp map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&listResp)
	resp.Body.Close()
	if listResp["hostname"] != "EDUMEDIA-PC" {
		t.Fatalf("unexpected hostname: %+v", listResp)
	}

	// 3. PC starts polling in background and completes job
	done := make(chan struct{})
	go func() {
		defer close(done)
		pollResp, err := http.Get(srv.URL + "/api/pc/poll?code=EDU-1234")
		if err != nil || pollResp.StatusCode != http.StatusOK {
			t.Errorf("poll failed: %v", err)
			return
		}
		var job RelayJob
		_ = json.NewDecoder(pollResp.Body).Decode(&job)
		pollResp.Body.Close()

		resBody, _ := json.Marshal(JobResult{JobID: job.ID, OK: true, Message: "Printed to " + job.Printer})
		r2, err := http.Post(srv.URL+"/api/pc/result", "application/json", bytes.NewReader(resBody))
		if err != nil || r2.StatusCode != http.StatusOK {
			t.Errorf("result failed: %v", err)
			return
		}
		r2.Body.Close()
	}()

	// 4. Client sends test print and receives synchronous confirmation
	testBody, _ := json.Marshal(ClientTestRequest{Code: "EDU-1234", Printer: "EPSON L120 Series"})
	resp, err = http.Post(srv.URL+"/api/client/test", "application/json", bytes.NewReader(testBody))
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("client test failed: %v %v", err, resp)
	}
	resp.Body.Close()
	<-done
}
