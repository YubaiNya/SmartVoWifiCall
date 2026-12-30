package sip

import (
	"bytes"
	"context"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func smsTestRequest() *Message {
	// Binary class-2 TPDU. No real subscriber or message content is used.
	tp := []byte{0x40, 4, 0x91, 0x21, 0x43, 0x7f, 0xf6, 0x62, 0x21, 0x10, 0x21, 0, 0, 0, 7, 5, 0, 3, 8, 2, 1, 0xff}
	body := append([]byte{RPDataN2MS, 9, 3, 0x91, 0x21, 0x43, 0, byte(len(tp))}, tp...)
	m := &Message{Method: "MESSAGE", RequestURI: "sip:synthetic@ims.example", Body: body}
	for _, h := range []HeaderKV{{"Via", "SIP/2.0/UDP 10.99.0.1;branch=z9hG4bK-sms"}, {"From", "<sip:gateway@ims.example>;tag=remote"}, {"P-Asserted-Identity", "<sip:gateway@ims.example>"}, {"To", "<sip:synthetic@ims.example>"}, {"Call-ID", "synthetic-sms"}, {"CSeq", "1 MESSAGE"}, {"Content-Type", "application/vnd.3gpp.sms"}} {
		m.AddHeader(h.Name, h.Value)
	}
	return m
}

func replyToSMS(t *testing.T, ua *Client, req *Message) {
	t.Helper()
	response := callReply(req, 200)
	ua.mu.Lock()
	tx := ua.pendingTx[extractBranch(req.GetHeader("Via"))]
	ua.mu.Unlock()
	if tx == nil {
		t.Fatalf("report transaction missing: method=%s response=%v status=%d via=%q", req.Method, req.IsResponse, req.StatusCode, req.GetHeader("Via"))
	}
	tx.responses <- response
}

func TestSMSAndroidAckRoutesAndCorrelatesReport(t *testing.T) {
	ua, sock := callTestPair(t)
	ua.serviceRoute = "<sip:route.example;lr>"
	req := smsTestRequest()
	ua.handleIncomingRequest(req)
	transport, _ := readCallMessage(t, sock)
	if transport.GetHeader("Contact") != "" {
		t.Fatal("MESSAGE response must not create a dialog")
	}
	pending := ua.PendingSMS()
	if len(pending) != 1 {
		t.Fatal("pending delivery missing")
	}
	id := pending[0]["smsId"].(string)
	if err := ua.AcknowledgeSMS(id, 1, nil); err != nil {
		t.Fatal(err)
	}
	report, _ := readCallMessage(t, sock)
	if report.RequestURI != "sip:gateway@ims.example" || report.GetHeader("In-Reply-To") != req.GetHeader("Call-ID") || report.GetHeader("Route") != ua.serviceRoute || !bytes.Equal(report.Body, []byte{2, 9}) {
		t.Fatal("wrong delivery report destination/correlation/body")
	}
	replyToSMS(t, ua, report)
	if len(ua.PendingSMS()) != 0 {
		t.Fatal("accepted delivery still pending")
	}
}

func TestSMSReceiptSurvivesReconnectWithoutStoringContent(t *testing.T) {
	ua, sock := callTestPair(t)
	ua.cfg.SMSReceiptPath = filepath.Join(t.TempDir(), "receipts.json")
	req := smsTestRequest()
	ua.handleIncomingRequest(req)
	readCallMessage(t, sock)
	id := ua.PendingSMS()[0]["smsId"].(string)
	if err := ua.AcknowledgeSMS(id, 1, nil); err != nil {
		t.Fatal(err)
	}
	report, _ := readCallMessage(t, sock)
	replyToSMS(t, ua, report)
	raw, err := os.ReadFile(ua.cfg.SMSReceiptPath)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(raw, []byte("gateway")) || bytes.Contains(raw, []byte("pdu")) {
		t.Fatal("receipt stored sensitive content")
	}
	next, nextSock := callTestPair(t)
	next.cfg.SMSReceiptPath = ua.cfg.SMSReceiptPath
	next.loadSMSReceipts()
	calls := 0
	next.cfg.OnEvent = func(string, map[string]any) { calls++ }
	next.handleIncomingRequest(req)
	// The ESP test pipe and UDP may reorder the transport reply and RP report.
	first, _ := readCallMessage(t, nextSock)
	second, _ := readCallMessage(t, nextSock)
	response, repeated := first, second
	if !first.IsResponse {
		response, repeated = second, first
	}
	if !response.IsResponse || response.StatusCode != 200 || repeated.Method != "MESSAGE" || !bytes.Equal(repeated.Body, []byte{2, 9}) {
		t.Fatal("missing transport reply or duplicate delivery report")
	}
	replyToSMS(t, next, repeated)
	if calls != 0 {
		t.Fatal("already accepted message delivered after reconnect")
	}
}

func TestSMSNegativeAckAndDistinctTimestamp(t *testing.T) {
	ua, sock := callTestPair(t)
	ua.handleIncomingRequest(smsTestRequest())
	readCallMessage(t, sock)
	id := ua.PendingSMS()[0]["smsId"].(string)
	if err := ua.AcknowledgeSMS(id, 3, nil); err != nil {
		t.Fatal(err)
	}
	report, _ := readCallMessage(t, sock)
	if !bytes.Equal(report.Body, []byte{4, 9, 1, 22}) {
		t.Fatal("memory capacity failure lost")
	}
	replyToSMS(t, ua, report)
	req := smsTestRequest()
	req.Body[8+9] = 1
	ua.handleIncomingRequest(req)
	readCallMessage(t, sock)
	if len(ua.PendingSMS()) != 1 || ua.PendingSMS()[0]["smsId"] == id {
		t.Fatal("distinct TPDU timestamp incorrectly deduplicated")
	}
}

func TestSMSSubmitPreservesPDUAndWaitsForRP(t *testing.T) {
	for _, cause := range []int{0, 21} {
		t.Run(fmt.Sprint(cause), func(t *testing.T) {
			ua, sock := callTestPair(t)
			tp := []byte{0x61, 7, 4, 0x91, 0x21, 0x43, 0, 4, 7, 5, 0, 3, 8, 2, 1, 0xff}
			ctx, cancel := context.WithTimeout(context.Background(), time.Second)
			defer cancel()
			done := make(chan error, 1)
			go func() {
				r, e := ua.SendSMSPDU(ctx, "03912143", tp)
				if e == nil && r["rpAck"] != true {
					e = fmt.Errorf("missing RP success")
				}
				done <- e
			}()
			msg, p := readCallMessage(t, sock)
			if msg.RequestURI != "tel:+1234" || !bytes.Equal(msg.Body[8:], tp) {
				t.Fatal("SMSC or original TPDU not preserved")
			}
			if msg.GetHeader("P-Preferred-Identity") != "" || msg.GetHeader("Accept-Contact") != "" ||
				msg.GetHeader("Request-Disposition") != "" {
				t.Fatal("O2-specific SMS headers leaked to the standard profile")
			}
			_ = sock.WriteTo(p.SrcIP, p.SrcPort, callReply(msg, 202).Encode())
			select {
			case <-done:
				t.Fatal("SIP 202 alone completed SMS")
			case <-time.After(20 * time.Millisecond):
			}
			report := smsTestRequest()
			report.Body = []byte{3, msg.Body[1]}
			report.AddHeader("In-Reply-To", msg.GetHeader("Call-ID"))
			if cause != 0 {
				report.Body = []byte{5, msg.Body[1], 1, byte(cause)}
			}
			_ = sock.WriteTo(p.SrcIP, p.SrcPort, report.Encode())
			err := <-done
			if cause == 0 && err != nil {
				t.Fatal(err)
			}
			if cause != 0 && (err == nil || err.Error() != "SMS_RP_ERROR_21") {
				t.Fatal("RP failure not propagated")
			}
		})
	}
}

func TestSMSLateWrongReportCannotAcceptSend(t *testing.T) {
	ua, sock := callTestPair(t)
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	done := make(chan error, 1)
	go func() {
		_, e := ua.SendSMSPDU(ctx, "+447700900000", []byte{1, 7, 4, 0x91, 0x21, 0x43, 0, 0, 1, 65})
		done <- e
	}()
	msg, p := readCallMessage(t, sock)
	_ = sock.WriteTo(p.SrcIP, p.SrcPort, callReply(msg, 202).Encode())
	report := smsTestRequest()
	report.Body = []byte{3, msg.Body[1]}
	report.AddHeader("In-Reply-To", "another-submit")
	_ = sock.WriteTo(p.SrcIP, p.SrcPort, report.Encode())
	if err := <-done; err == nil || err.Error() != "SMS_RP_TIMEOUT" {
		t.Fatal("unrelated report completed submission")
	}
}

func TestSMSNetworkRetransmissionDeliveredOnce(t *testing.T) {
	ua, _ := callTestPair(t)
	var received []map[string]any
	ua.cfg.OnEvent = func(name string, data map[string]any) {
		if name == "smsReceived" {
			received = append(received, data)
		}
	}
	req := smsTestRequest()
	ua.handleIncomingRequest(req)
	ua.handleIncomingRequest(req)
	if len(received) != 1 {
		t.Fatalf("one network transaction produced %d application deliveries", len(received))
	}
}

func TestSMSPreservesOriginalPDU(t *testing.T) {
	ua, _ := callTestPair(t)
	var event map[string]any
	ua.cfg.OnEvent = func(name string, data map[string]any) {
		if name == "smsReceived" {
			event = data
		}
	}
	req := smsTestRequest()
	ua.handleIncomingRequest(req)
	encoded, _ := event["pdu"].(string)
	got, _ := base64.StdEncoding.DecodeString(encoded)
	want := append([]byte{3, 0x91, 0x21, 0x43}, req.Body[8:]...)
	if !reflect.DeepEqual(got, want) {
		t.Fatal("original SMSC/PID/DCS/UDH/TPDU lost")
	}
}

func TestSMSDoesNotAckBeforeAndroid(t *testing.T) {
	ua, sock := callTestPair(t)
	ua.handleIncomingRequest(smsTestRequest())
	msg, _ := readCallMessage(t, sock)
	if !msg.IsResponse || msg.StatusCode != 200 {
		t.Fatal("missing SIP transport response")
	}
	if _, err := sock.ReadFrom(time.Now().Add(30 * time.Millisecond)); err == nil {
		t.Fatal("network delivery ACK sent before Android acceptance")
	}
}
