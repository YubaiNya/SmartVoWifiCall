package sip

import (
	"bytes"
	"context"
	"encoding/base64"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/diag"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/ipsec"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/simauth"
)

// Use a real pair of protected ports. A MESSAGE challenge must not replace
// the security associations installed during registration.
func smsProtectedPair(t *testing.T) (*Client, *ipsec.UDPSocket) {
	t.Helper()
	a, b := makeTestTunnelPair(t)
	server, err := b.BindUDP(5063)
	if err != nil {
		t.Fatal(err)
	}
	ua, err := NewClient(ClientConfig{Tunnel: a, PCSCF: net.IPv4(10, 99, 0, 1), IMSRealm: "ims.example",
		IMPU: "sip:synthetic@ims.example", IMPI: "synthetic@ims.example", SimAuth: &simauth.MockProvider{}, RequireIPSec: true, O2SMS: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ua.Close(); server.Close() })
	ik := bytes.Repeat([]byte{0x11}, 16)
	r := &Message{}
	r.AddHeader("Security-Server", "ipsec-3gpp;alg=hmac-sha-1-96;ealg=null;spi-c=111;spi-s=222;port-c=5062;port-s=5063")
	if err := ua.acceptSecurity(r, ik); err != nil {
		t.Fatal(err)
	}
	in, _ := ipsec.NewSA(222, ipsec.SuiteNullHMACSHA1, nil, ik, nil)
	out, _ := ipsec.NewSA(ua.security.spiClient, ipsec.SuiteNullHMACSHA1, nil, ik, nil)
	if err = b.InstallUDPProtection(&ipsec.UDPProtection{PeerIP: a.LocalIP(), LocalPort: 5063, RemotePort: ua.localPort(), In: in, Out: out}); err != nil {
		t.Fatal(err)
	}
	ua.mu.Lock()
	ua.registered = true
	ua.associatedURI = "sip:public@ims.example"
	ua.serviceRoute = "<sip:route.example;lr>"
	ua.mu.Unlock()
	return ua, server
}

func startSMSSubmit(t *testing.T, ua *Client) <-chan error {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	t.Cleanup(cancel)
	done := make(chan error, 1)
	go func() {
		_, err := ua.SendSMSPDU(ctx, "+1234", []byte{1, 7, 4, 0x91, 0x21, 0x43, 0, 0, 1, 65})
		done <- err
	}()
	return done
}

func TestSMSSubmitAKA(t *testing.T) {
	for _, tc := range []struct {
		status                          int
		challenge, auth, algorithm, qop string
		repeat                          bool
	}{
		{401, "WWW-Authenticate", "Authorization", "AKAv1-MD5", "", false},
		{407, "Proxy-Authenticate", "Proxy-Authorization", "AKAv2-MD5", "auth", false},
		{401, "WWW-Authenticate", "Authorization", "AKAv1-MD5", "auth", true},
	} {
		t.Run(fmt.Sprint(tc.status, tc.qop), func(t *testing.T) {
			ua, sock := smsProtectedPair(t)
			done := startSMSSubmit(t, ua)
			first, p := readCallMessage(t, sock)
			if first.GetHeader("P-Preferred-Identity") != "<sip:public@ims.example>" || first.GetHeader(tc.auth) != "" {
				t.Fatal("wrong public identity or unsolicited credentials")
			}
			challenge := callReply(first, tc.status)
			v := bytes.Repeat([]byte{0x42}, 16)
			nonce := base64.StdEncoding.EncodeToString(append(v, v...))
			value := fmt.Sprintf(`Digest realm="ims.example", algorithm=%s, nonce="%s", opaque="opaque"`, tc.algorithm, nonce)
			if tc.qop != "" {
				value += `, qop="auth-int,auth"`
			}
			challenge.AddHeader(tc.challenge, value)
			if err := sock.WriteTo(p.SrcIP, p.SrcPort, challenge.Encode()); err != nil {
				t.Fatal(err)
			}
			second, q := readCallMessage(t, sock)
			for _, name := range []string{"From", "To", "Call-ID", "Route", "Security-Verify", "P-Preferred-Identity"} {
				if first.GetHeader(name) == "" || first.GetHeader(name) != second.GetHeader(name) {
					t.Fatalf("%s changed or missing", name)
				}
			}
			if second.Method != "MESSAGE" || second.RequestURI != first.RequestURI || !bytes.Equal(second.Body, first.Body) ||
				extractBranch(first.GetHeader("Via")) == extractBranch(second.GetHeader("Via")) || ParseCSeqNumber(second.GetHeader("CSeq")) != ParseCSeqNumber(first.GetHeader("CSeq"))+1 {
				t.Fatal("invalid SMS retry transaction")
			}
			params := ParseDigestParams(second.GetHeader(tc.auth))
			keys, _ := (&simauth.MockProvider{}).Authenticate(context.Background(), simauth.AuthRequest{RAND: v, AUTN: v})
			want := ComputeAKADigest(ua.cfg.IMPI, ua.cfg.IMSRealm, "MESSAGE", first.RequestURI, nonce, "00000001", params["cnonce"], tc.qop, tc.algorithm, keys.RES, keys.IK, keys.CK)
			if params["uri"] != first.RequestURI || params["response"] != want || params["qop"] != tc.qop || params["opaque"] != "opaque" {
				t.Fatal("wrong MESSAGE digest")
			}
			if tc.repeat {
				reject := callReply(second, tc.status)
				reject.AddHeader(tc.challenge, value)
				_ = sock.WriteTo(q.SrcIP, q.SrcPort, reject.Encode())
				if err := <-done; err == nil || err.Error() != "SMS_SIP_401" {
					t.Fatal("repeated challenge must stop")
				}
				if _, err := sock.ReadFrom(time.Now().Add(25 * time.Millisecond)); err == nil {
					t.Fatal("extra retry")
				}
				return
			}
			_ = sock.WriteTo(q.SrcIP, q.SrcPort, callReply(second, 202).Encode())
			report := smsTestRequest()
			report.Body = []byte{3, first.Body[1]}
			report.AddHeader("In-Reply-To", first.GetHeader("Call-ID"))
			_ = sock.WriteTo(q.SrcIP, q.SrcPort, report.Encode())
			if err := <-done; err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestSMSProtectedRouteAndVia(t *testing.T) {
	ua, sock := smsProtectedPair(t)
	done := startSMSSubmit(t, ua)
	req, p := readCallMessage(t, sock)
	wantRoute := "<sip:10.99.0.1:5063;lr>, <sip:route.example;lr>"
	via := req.GetHeader("Via")
	if req.GetHeader("Route") != wantRoute || req.GetHeader("Require") != "sec-agree" || req.GetHeader("Proxy-Require") != "sec-agree" || req.GetHeader("Security-Verify") == "" {
		t.Fatal("incomplete protected MESSAGE routing")
	}
	if !strings.Contains(via, fmt.Sprintf(":%d;branch=", ua.contactPort())) || strings.Contains(via, ";rport") || p.SrcPort != ua.localPort() {
		t.Fatal("protected Via must advertise server port while sending from client port")
	}
	_ = sock.WriteTo(p.SrcIP, p.SrcPort, callReply(req, 403).Encode())
	if err := <-done; err == nil || err.Error() != "SMS_SIP_403" {
		t.Fatal("non-auth rejection lost")
	}
	ua.mu.Lock()
	ua.serviceRoute = wantRoute
	ua.mu.Unlock()
	if ua.smsMessage("tel:+1234", EncodeRPAck(1)).GetHeader("Route") != wantRoute {
		t.Fatal("duplicate P-CSCF route")
	}
	plain, _ := callTestPair(t)
	m := plain.smsMessage("tel:+1234", EncodeRPAck(1))
	if m.GetHeader("Route") != "" || m.GetHeader("Require") != "" || !strings.Contains(m.GetHeader("Via"), ";rport") {
		t.Fatal("unprotected routing changed")
	}
}

func TestSMSHomeDomainServiceCentre(t *testing.T) {
	ua, _ := smsProtectedPair(t)
	for _, list := range [][]string{{"<sip:alias@ims.example>, <tel:+12345>"}, {"<sip:alias@ims.example>", "<tel:+12345>"}} {
		ua.associatedTel = smsAssociatedTel(list)
		if ua.associatedTel != "tel:+12345" {
			t.Fatal("missing registered telephone identity")
		}
	}
	data := []byte{RPDataMS2N, 3, 0, 3, 0x91, 0x21, 0x43, 2, 1, 7}
	m := ua.smsMessage("tel:+1234", append([]byte(nil), data...))
	if m.RequestURI != "sip:+1234@ims.example;user=phone" || m.GetHeader("To") != "<"+m.RequestURI+">" ||
		smsURI(m.GetHeader("From")) != "tel:+12345" || m.GetHeader("P-Preferred-Identity") != "<tel:+12345>" ||
		!bytes.Equal(m.Body, data) {
		t.Fatal("invalid SMS submission identity, target or body")
	}
	if ua.effectiveFromURI() != "sip:public@ims.example" {
		t.Fatal("voice identity changed")
	}
	r := ua.smsMessage("tel:+4567", EncodeRPAck(9))
	if r.RequestURI != "tel:+4567" || smsURI(r.GetHeader("From")) != ua.effectiveFromURI() {
		t.Fatal("changed report routing")
	}
	ua.associatedTel = smsAssociatedTel([]string{"<tel:1234>, <tel:+bad>, <sip:alias@ims.example>"})
	if ua.associatedTel != "" || smsURI(ua.smsMessage("tel:+1234", data).GetHeader("From")) != ua.effectiveFromURI() {
		t.Fatal("bad telephone identity fallback")
	}
}

func TestSMSServiceIdentityPolicy(t *testing.T) {
	for _, valid := range []string{"tel:+44123", "sip:service@ims.example", "sip:sc.ims.example",
		"sip:+44123@sc.ims.example;user=phone", "SIP:sc@IMS.EXAMPLE"} {
		if !validServiceIdentity(valid, "ims.example") {
			t.Fatalf("rejected valid identity %q", valid)
		}
	}
	for _, forbidden := range []string{"", "tel:1234", "tel:+1;ext=34", "tel:+000", "sip:@ims.example",
		"sip:service@other.example", "sip:a@notims.example", "sip:a@ims.example.invalid",
		"sip:a@ims.example\r\nX: a", "sip:a@ims.example?To=b", "sip:sc@ims.example;transport=tcp",
		"sip:a@x@ims.example", "sip:a@ims.example:5060", "sip:a:b@ims.example", "sip:a%0a@ims.example",
		"sip:bad..ims.example", "sip:sc@ims.example;user=phone", "sips:sc@ims.example"} {
		if validServiceIdentity(forbidden, "ims.example") {
			t.Fatalf("accepted unsafe route %q", forbidden)
		}
	}
}

func TestSMSCardServiceIdentityAndBareRejection(t *testing.T) {
	for _, psi := range []string{"sip:sc@ims.example", "tel:+447700900010"} {
		t.Run(psi[:3], func(t *testing.T) {
			ua, sock := smsProtectedPair(t)
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			tp := []byte{1, 7, 4, 0x91, 0x21, 0x43, 0, 0, 1, 65}
			done := make(chan error, 1)
			go func() {
				_, err := ua.SendSMSPDUWithPSI(ctx, "03912143", tp, psi)
				done <- err
			}()
			req, peer := readCallMessage(t, sock)
			if req.RequestURI != psi || req.GetHeader("To") != "<"+psi+">" ||
				!bytes.Equal(req.Body[2:8], []byte{0, 3, 0x91, 0x21, 0x43, byte(len(tp))}) || !bytes.Equal(req.Body[8:], tp) {
				t.Fatal("card service URI must change only the SIP destination")
			}
			if req.GetHeader("Request-Disposition") != "no-fork" ||
				!strings.Contains(req.GetHeader("Accept-Contact"), "+g.3gpp.smsip") ||
				req.GetHeader("Security-Verify") == "" || req.GetHeader("Contact") != "" {
				t.Fatal("bad protected SMS feature headers")
			}
			resp := callReply(req, 407)
			if err := sock.WriteTo(peer.SrcIP, peer.SrcPort, resp.Encode()); err != nil {
				t.Fatal(err)
			}
			if err := <-done; err == nil || err.Error() != "SMS_SIP_407_NO_CHALLENGE" {
				t.Fatal("bare proxy rejection not propagated")
			}
			if _, err := sock.ReadFrom(time.Now().Add(30 * time.Millisecond)); err == nil {
				t.Fatal("unexpected fallback submission")
			}
		})
	}
}

func TestSMSNoSendForInvalidCardOrCancelledSubmit(t *testing.T) {
	ua, sock := smsProtectedPair(t)
	tp := []byte{1, 7, 4, 0x91, 0x21, 0x43, 0, 0, 1, 65}
	if _, err := ua.SendSMSPDUWithPSI(context.Background(), "+1234", tp, "sip:sc@other.example"); err == nil || err.Error() != "SMS_PSI_INVALID" {
		t.Fatal("foreign PSI not rejected")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := ua.SendSMSPDU(ctx, "+1234", tp); err != context.Canceled {
		t.Fatal("cancelled SMS was not aborted")
	}
	if _, err := sock.ReadFrom(time.Now().Add(25 * time.Millisecond)); err == nil {
		t.Fatal("unexpected transmission")
	}
	plain, _ := callTestPair(t)
	plain.cfg.O2SMS = true
	if _, err := plain.SendSMSPDU(context.Background(), "+1234", tp); err == nil || err.Error() != "SMS_PROTECTION_REQUIRED" {
		t.Fatal("O2 submit allowed without negotiated IMS security")
	}
}

func TestSMSUnrelatedReportDoesNotCompleteO2Submission(t *testing.T) {
	ua, sock := smsProtectedPair(t)
	done := startSMSSubmit(t, ua)
	req, p := readCallMessage(t, sock)
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, callReply(req, 202).Encode()); err != nil {
		t.Fatal(err)
	}
	report := smsTestRequest()
	report.Body = []byte{3, req.Body[1]}
	report.AddHeader("In-Reply-To", "another-submit")
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, report.Encode()); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
		t.Fatal("wrong Call-ID completed submission")
	case <-time.After(25 * time.Millisecond):
	}
	report.SetHeader("In-Reply-To", req.GetHeader("Call-ID"))
	if err := sock.WriteTo(p.SrcIP, p.SrcPort, report.Encode()); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestSMSRejectionPrivacy(t *testing.T) {
	dir := t.TempDir()
	log, err := diag.NewLogger(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer log.Close()
	c := &Client{cfg: ClientConfig{Logger: log}}
	r := &Message{IsResponse: true, StatusCode: 401, Reason: "private-marker"}
	r.AddHeader("WWW-Authenticate", "private-marker")
	r.AddHeader("Warning", "399 private-marker")
	r.AddHeader("Reason", "Q.850;cause=21;text=private-marker")
	c.smsRejection(r)
	b, err := os.ReadFile(filepath.Join(dir, "auth.jsonl"))
	if err != nil || bytes.Contains(b, []byte("private-marker")) ||
		!bytes.Contains(b, []byte("\"cause\":21")) || !bytes.Contains(b, []byte("\"warningCode\":399")) {
		t.Fatal("diagnostic must contain only bounded rejection data", err)
	}
}

func TestSMSUnconfirmedNoResubmit(t *testing.T) {
	ua, sock := smsProtectedPair(t)
	// Cross the old UDP retransmission boundary without letting the mock answer.
	ctx, cancel := context.WithTimeout(context.Background(), 3500*time.Millisecond)
	defer cancel()
	done := make(chan error, 1)
	go func() {
		_, err := ua.SendSMSPDU(ctx, "+1234", []byte{1, 7, 4, 0x91, 0x21, 0x43, 0, 0, 1, 65})
		done <- err
	}()
	readCallMessage(t, sock)
	if err := <-done; err != context.DeadlineExceeded {
		t.Fatal("unexpected submission result", err)
	}
	if _, err := sock.ReadFrom(time.Now().Add(20 * time.Millisecond)); err == nil {
		t.Fatal("SMS was submitted again after a lost response")
	}
}

func TestSMSSubmitRejectsInvalidChallenge(t *testing.T) {
	nonce := base64.StdEncoding.EncodeToString(make([]byte, 32))
	for _, header := range []string{"", `Digest realm="other.example", algorithm=AKAv1-MD5, nonce="` + nonce + `"`,
		`Digest realm="ims.example", algorithm=AKAv1-MD5, nonce="` + nonce,
		`Digest realm="ims.example", algorithm=MD5, nonce="` + nonce + `"`,
		`Digest realm="ims.example", algorithm=AKAv1-MD5, nonce="bad"`,
		`Digest realm="ims.example", algorithm=AKAv1-MD5, nonce="` + nonce + `", qop="auth-int"`} {
		ua, sock := smsProtectedPair(t)
		done := startSMSSubmit(t, ua)
		req, p := readCallMessage(t, sock)
		r := callReply(req, 401)
		if header != "" {
			r.AddHeader("WWW-Authenticate", header)
		}
		_ = sock.WriteTo(p.SrcIP, p.SrcPort, r.Encode())
		want := "SMS_SIP_401"
		if header == "" {
			want = "SMS_SIP_401_NO_CHALLENGE"
		}
		if err := <-done; err == nil || err.Error() != want {
			t.Fatal("invalid challenge accepted")
		}
		if _, err := sock.ReadFrom(time.Now().Add(25 * time.Millisecond)); err == nil {
			t.Fatal("unexpected authenticated request")
		}
	}
}
