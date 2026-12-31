package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// post sends a job to the handler the way the agent does and returns the recorded reply.
func post(t *testing.T, body string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/run", strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	run(rec, req)
	return rec
}

func jobBody(typ, payload string) string {
	return `{"job_id":"s0-g1-7","type":"` + typ + `","payload":` + payload + `,"attempt":1}`
}

// The hash is of the payload exactly as it arrived, so the same job always gives the same result.
func TestHashReturnsSha256OfThePayload(t *testing.T) {
	payload := `{"text":"hello"}`
	rec := post(t, jobBody("hash", payload))

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200 (body %q)", rec.Code, rec.Body.String())
	}
	var got struct {
		Sha256 string `json:"sha256"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("reply isn't JSON: %v (%q)", err, rec.Body.String())
	}
	sum := sha256.Sum256([]byte(payload))
	if want := hex.EncodeToString(sum[:]); got.Sha256 != want {
		t.Errorf("sha256 = %q, want %q", got.Sha256, want)
	}
}

// One endpoint, switching on type: a type this function doesn't do will never work, so 422.
func TestUnknownTypeIsPermanent(t *testing.T) {
	rec := post(t, jobBody("resize_image", `{}`))

	if rec.Code != http.StatusUnprocessableEntity {
		t.Errorf("status = %d, want 422", rec.Code)
	}
}

// Test switches, so a demo can show every outcome on demand.
func TestFailPermanentAnswers422(t *testing.T) {
	rec := post(t, jobBody("hash", `{"fail":"permanent"}`))

	if rec.Code != http.StatusUnprocessableEntity {
		t.Errorf("status = %d, want 422", rec.Code)
	}
	if rec.Body.Len() == 0 {
		t.Error("422 should say why")
	}
}

func TestFailRetryAnswers500(t *testing.T) {
	rec := post(t, jobBody("hash", `{"fail":"retry"}`))

	if rec.Code != http.StatusInternalServerError {
		t.Errorf("status = %d, want 500", rec.Code)
	}
}

func TestSleepDelaysTheAnswer(t *testing.T) {
	start := time.Now()
	rec := post(t, jobBody("hash", `{"sleep_ms":100}`))

	if took := time.Since(start); took < 100*time.Millisecond {
		t.Errorf("answered after %v, want at least 100ms", took)
	}
	if rec.Code != http.StatusOK {
		t.Errorf("status = %d, want 200 after the sleep", rec.Code)
	}
}

// The crash switch exits the process, so kubelet restarts the container.
func TestCrashExitsTheProcess(t *testing.T) {
	code := -1
	original := exit
	// Stand-in for os.Exit: records the code, then stops the handler the way exiting would.
	exit = func(c int) { code = c; panic("exited") }
	defer func() {
		exit = original
		recover()
		if code != 1 {
			t.Errorf("exit code = %d, want 1", code)
		}
	}()

	post(t, jobBody("hash", `{"crash":true}`))
}

// A body that isn't a job is the caller's mistake, not ours to retry forever, but it's also
// not "the work failed": 400, which the agent treats as try again, bounded by max attempts.
func TestMalformedJobIs400(t *testing.T) {
	rec := post(t, `not json`)

	if rec.Code != http.StatusBadRequest {
		t.Errorf("status = %d, want 400", rec.Code)
	}
}

func TestOnlyPostIsAllowed(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/run", nil)
	rec := httptest.NewRecorder()
	run(rec, req)

	if rec.Code != http.StatusMethodNotAllowed {
		t.Errorf("status = %d, want 405", rec.Code)
	}
}
