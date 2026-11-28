package sip

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/diag"
)

func TestCallJournalPreservesSignalsWithoutIdentifiers(t *testing.T) {
	dir := t.TempDir()
	logger, err := diag.NewLogger(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer logger.Close()
	c := &Client{cfg: ClientConfig{Logger: logger, Slot: 1}, epoch: "synthetic-epoch"}
	inv := &Message{Method: "INVITE", RequestURI: "tel:123", Body: []byte("v=0\r\no=private-user 1 1 IN IP4 192.0.2.12\r\na=rtpmap:104 AMR-WB/16000/1\r\na=des:qos mandatory local sendrecv\r\na=private:private-media-content\r\n")}
	for _, h := range []HeaderKV{{"Via", "SIP/2.0/UDP 192.0.2.12:5060;branch=z9hG4bK-private-branch"}, {"Call-ID", "private-dialog@192.0.2.12"}, {"CSeq", "2 INVITE"}, {"From", "sip:private-subscriber@ims.example"}, {"To", "tel:+447700900123"}, {"Authorization", "Digest nonce=private-nonce,response=private-proof"}, {"Content-Type", "application/sdp"}, {"Require", "100rel,precondition,private-extension"}} {
		inv.AddHeader(h.Name, h.Value)
	}
	c.traceRegistration("out", inv)
	response := callReply(inv, 487)
	response.Reason = "private-reason-text"
	response.AddHeader("Reason", `Q.850;cause=16;text="private-reason-text", SIP;cause=487`)
	c.traceRegistration("in", response)
	data, err := os.ReadFile(filepath.Join(dir, "auth.jsonl"))
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{"tel:123", "447700900123", "private-user", "192.0.2.12", "private-subscriber", "private-dialog", "private-branch", "private-nonce", "private-proof", "private-reason-text", "private-media-content", "private-extension"} {
		if strings.Contains(string(data), secret) {
			t.Fatalf("call journal leaked %s", secret)
		}
	}
	lines := strings.Split(strings.TrimSpace(string(data)), "\n")
	if len(lines) != 2 {
		t.Fatalf("call trace missing: %d", len(lines))
	}
	var sent, received map[string]any
	if json.Unmarshal([]byte(lines[0]), &sent) != nil || json.Unmarshal([]byte(lines[1]), &received) != nil {
		t.Fatal("bad trace JSON")
	}
	if sent["dialog"] != received["dialog"] || sent["transaction"] != received["transaction"] {
		t.Fatal("transaction correlation lost")
	}
	if received["status"] != float64(487) || sent["authorizationPresent"] != true || sent["mediaPreconditions"] != true {
		t.Fatal("useful call evidence lost")
	}
	if sent["mediaCodecs"].(map[string]any)["AMR-WB"] != true || len(received["reasonCauses"].([]any)) != 2 {
		t.Fatal("codec or standard cause missing")
	}
}

func TestCallTerminationSurvivesIdleSnapshot(t *testing.T) {
	c := &Client{epoch: "synthetic-epoch"}
	d := &callDialog{stage: "DIALING", sipCallID: "private-id", doneCh: make(chan struct{})}
	c.activeCall = d
	c.endDialog(d, "SIP_487")
	if c.CallSnapshot()["stage"] != "IDLE" {
		t.Fatal("call not ended")
	}
	last := c.LastCallTermination()
	if last["sipStatus"] != 487 || last["origin"] != "NETWORK_RESPONSE" || last["phase"] != "DIALING" {
		t.Fatalf("failure detail lost: %v", last)
	}
	last["reason"] = "tampered"
	if c.LastCallTermination()["reason"] != "SIP_487" {
		t.Fatal("mutable diagnostics escaped")
	}
}
