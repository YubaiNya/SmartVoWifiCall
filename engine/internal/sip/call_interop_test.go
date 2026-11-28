package sip

import (
	"context"
	"net"
	"reflect"
	"testing"
	"time"

	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/ipsec"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/simauth"
)

func callTestPair(t *testing.T) (*Client, *ipsec.UDPSocket) {
	t.Helper()
	a, b := makeTestTunnelPair(t)
	sock, err := b.BindUDP(5060)
	if err != nil {
		t.Fatal(err)
	}
	ua, err := NewClient(ClientConfig{Tunnel: a, PCSCF: net.IPv4(10, 99, 0, 1), IMSRealm: "ims.example", IMPU: "sip:synthetic@ims.example", IMPI: "synthetic@ims.example", SimAuth: &simauth.MockProvider{}})
	if err != nil {
		t.Fatal(err)
	}
	ua.mu.Lock()
	ua.registered = true
	ua.mu.Unlock()
	t.Cleanup(func() { ua.Close(); sock.Close() })
	return ua, sock
}

func readCallMessage(t *testing.T, s *ipsec.UDPSocket) (*Message, ipsec.UDPPacket) {
	t.Helper()
	p, err := s.ReadFrom(time.Now().Add(2 * time.Second))
	if err != nil {
		t.Fatal(err)
	}
	m, err := ParseMessage(p.Payload)
	if err != nil {
		t.Fatal(err)
	}
	return m, p
}

func callReply(req *Message, status int) *Message {
	r := &Message{IsResponse: true, StatusCode: status, Reason: "Synthetic"}
	for _, name := range []string{"Via", "From", "Call-ID", "CSeq"} {
		r.AddHeader(name, req.GetHeader(name))
	}
	r.AddHeader("To", req.GetHeader("To")+";tag=remote-test")
	return r
}

func TestNon2xxAckMatchesOriginalTransaction(t *testing.T) {
	ua, sock := callTestPair(t)
	ua.serviceRoute = "<sip:first.example;lr>, <sip:second.example;lr>"
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { _, err := ua.Dial(ctx, "tel:+447700900123"); done <- err }()
	inv, p := readCallMessage(t, sock)
	reply := callReply(inv, 487)
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, reply.Encode()); err != nil {
		t.Fatal(err)
	}
	ack, _ := readCallMessage(t, sock)
	if ack.Method != "ACK" || ack.RequestURI != inv.RequestURI || ack.GetHeader("Via") != inv.GetHeader("Via") || ack.GetHeader("From") != inv.GetHeader("From") || !reflect.DeepEqual(ack.GetAllHeaders("Route"), inv.GetAllHeaders("Route")) {
		t.Fatalf("non-2xx ACK must retain INVITE transaction/route: method=%s sameVia=%t sameRoute=%t", ack.Method, ack.GetHeader("Via") == inv.GetHeader("Via"), reflect.DeepEqual(ack.GetAllHeaders("Route"), inv.GetAllHeaders("Route")))
	}
	if ack.GetHeader("To") != reply.GetHeader("To") {
		t.Fatal("ACK lost remote To tag")
	}
	if err := <-done; err == nil || err.Error() != "SIP_INVITE_487" {
		t.Fatalf("failure lost: %v", err)
	}
	if !ua.Registered() {
		t.Fatal("failed call invalidated IMS registration")
	}
}

func TestSuccessAckUsesNewTransactionAndDialogRoute(t *testing.T) {
	ua, sock := callTestPair(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { _, err := ua.Dial(ctx, "tel:+447700900123"); done <- err }()
	inv, p := readCallMessage(t, sock)
	reply := callReply(inv, 200)
	reply.AddHeader("Contact", "<sip:callee@target.example;transport=udp>")
	reply.AddHeader("Record-Route", "<sip:first.example;lr>, <sip:second.example;lr>")
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, reply.Encode()); err != nil {
		t.Fatal(err)
	}
	ack, _ := readCallMessage(t, sock)
	if ack.Method != "ACK" || extractBranch(ack.GetHeader("Via")) == extractBranch(inv.GetHeader("Via")) || ack.RequestURI != "sip:callee@target.example;transport=udp" {
		t.Fatal("2xx ACK lost independent dialog transaction")
	}
	if !reflect.DeepEqual(ack.GetAllHeaders("Route"), []string{"<sip:second.example;lr>", "<sip:first.example;lr>"}) {
		t.Fatal("2xx ACK route order wrong")
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestCancelRetainsOriginalInviteHeaders(t *testing.T) {
	ua, sock := callTestPair(t)
	// Model protected-port and IPv6 Via formatting independently of the outer test tunnel.
	ua.localIP = net.ParseIP("2001:db8::2")
	ua.protectedPort.Store(6200)
	ua.serviceRoute = "<sip:original.example;lr>"
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { _, err := ua.Dial(ctx, "tel:+447700900123"); done <- err }()
	inv, p := readCallMessage(t, sock)
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, callReply(inv, 100).Encode()); err != nil {
		t.Fatal(err)
	}
	call := ua.CallSnapshot()["callId"].(string)
	ua.mu.Lock()
	ua.serviceRoute = "<sip:changed.example;lr>"
	ua.mu.Unlock()
	if _, err := ua.CancelCall(ctx, call); err != nil {
		t.Fatal(err)
	}
	msg, _ := readCallMessage(t, sock)
	for _, name := range []string{"Via", "From", "To", "Call-ID", "Route"} {
		if msg.GetHeader(name) != inv.GetHeader(name) {
			t.Fatalf("CANCEL changed original %s", name)
		}
	}
	if msg.Method != "CANCEL" || msg.RequestURI != inv.RequestURI {
		t.Fatal("CANCEL target changed")
	}
	<-done
}

func TestDialogRouteSetReversesAllValues(t *testing.T) {
	c := &Client{}
	d := &callDialog{}
	r := &Message{}
	r.AddHeader("Record-Route", `"edge, one" <sip:first.example;lr>, <sip:second.example;lr>`)
	r.AddHeader("Record-Route", "<sip:third.example;lr>")
	c.captureDialogRouting(d, r)
	want := []string{"<sip:third.example;lr>", "<sip:second.example;lr>", `"edge, one" <sip:first.example;lr>`}
	if !reflect.DeepEqual(d.routeSet, want) {
		t.Fatalf("wrong route order: %v", d.routeSet)
	}
}

func TestInviteRejectsUnrelatedResponses(t *testing.T) {
	for _, kind := range []string{"method", "sequence", "call-id"} {
		t.Run(kind, func(t *testing.T) {
			ua, sock := callTestPair(t)
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			done := make(chan error, 1)
			go func() { _, err := ua.Dial(ctx, "tel:+447700900123"); done <- err }()
			inv, p := readCallMessage(t, sock)
			wrong := callReply(inv, 200)
			for i := range wrong.Headers {
				if wrong.Headers[i].Name == "CSeq" && kind == "method" {
					wrong.Headers[i].Value = "2 CANCEL"
				}
				if wrong.Headers[i].Name == "CSeq" && kind == "sequence" {
					wrong.Headers[i].Value = "999 INVITE"
				}
				if wrong.Headers[i].Name == "Call-ID" && kind == "call-id" {
					wrong.Headers[i].Value = "other-synthetic-dialog"
				}
			}
			if err := sock.WriteTo(p.SrcIP, p.SrcPort, wrong.Encode()); err != nil {
				t.Fatal(err)
			}
			select {
			case err := <-done:
				t.Fatalf("unrelated response completed INVITE: %v", err)
			case <-time.After(40 * time.Millisecond):
			}
			if err := sock.WriteTo(p.SrcIP, p.SrcPort, callReply(inv, 486).Encode()); err != nil {
				t.Fatal(err)
			}
			if err := <-done; err == nil || err.Error() != "SIP_INVITE_486" {
				t.Fatalf("matching response lost: %v", err)
			}
		})
	}
}

func TestRegistrationPreservesCompleteServiceRoute(t *testing.T) {
	ua, sock := callTestPair(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- ua.Register(ctx) }()
	req, p := readCallMessage(t, sock)
	resp := callReply(req, 200)
	resp.AddHeader("Service-Route", "<sip:first.example;lr>")
	resp.AddHeader("Service-Route", "<sip:second.example;lr>")
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, resp.Encode()); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if ua.effectiveServiceRoute() != "<sip:first.example;lr>, <sip:second.example;lr>" {
		t.Fatal("registration lost a Service-Route value")
	}
}
