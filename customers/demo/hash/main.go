// The demo customer's "hash" function: a handler that knows nothing about Conveyor
// except the contract. It serves POST /run on :8080 and answers 200, 422 or anything else.
//
// Written in Go on purpose: a customer's handler can be any language that speaks HTTP.
package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"log"
	"net/http"
	"os"
	"time"
)

// exit is a variable so the tests can check a crash without killing the test process.
var exit = os.Exit

// job is what the agent sends. Payload stays raw so the hash is of the exact bytes the
// customer's app submitted.
type job struct {
	JobID   string          `json:"job_id"`
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"payload"`
	Attempt int             `json:"attempt"`
}

// switches are optional payload fields that make the demo misbehave on purpose, so every
// outcome (permanent, try again, slow, crash) can be shown on demand.
type switches struct {
	Fail    string `json:"fail"`
	SleepMs int    `json:"sleep_ms"`
	Crash   bool   `json:"crash"`
}

func run(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		http.Error(w, "use POST", http.StatusMethodNotAllowed)
		return
	}
	var j job
	if err := json.NewDecoder(r.Body).Decode(&j); err != nil {
		http.Error(w, "body is not a job: "+err.Error(), http.StatusBadRequest)
		return
	}

	// One endpoint for the whole function; the type says which work to do.
	switch j.Type {
	case "hash":
		hash(w, j)
	default:
		// This function will never do that type, so retrying is pointless: 422.
		http.Error(w, "this function does not do type "+j.Type, http.StatusUnprocessableEntity)
	}
}

func hash(w http.ResponseWriter, j job) {
	var s switches
	// Ignoring the error is deliberate: a payload doesn't have to be an object to be hashed.
	_ = json.Unmarshal(j.Payload, &s)

	if s.Crash {
		log.Printf("job %s asked to crash", j.JobID)
		exit(1)
		return
	}
	if s.SleepMs > 0 {
		time.Sleep(time.Duration(s.SleepMs) * time.Millisecond)
	}
	switch s.Fail {
	case "permanent":
		http.Error(w, "asked to fail permanently", http.StatusUnprocessableEntity)
		return
	case "retry":
		http.Error(w, "asked to fail; try again", http.StatusInternalServerError)
		return
	}

	sum := sha256.Sum256(j.Payload)
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]string{"sha256": hex.EncodeToString(sum[:])})
}

func main() {
	http.HandleFunc("/run", run)
	log.Println("hash handler listening on :8080")
	log.Fatal(http.ListenAndServe(":8080", nil))
}
