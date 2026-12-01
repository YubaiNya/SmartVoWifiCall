package sip

import (
	"context"
	"net"
	"testing"
	"time"
)

func TestLocalDialTargetHasSubscriptionContext(t *testing.T) {
	for _, number := range []string{"888", "tel:888"} {
		target, err := dialTarget(number, "ims.example")
		if err != nil || target != "tel:888;phone-context=ims.example" {
			t.Fatal("local service number has no home context")
		}
	}
	target, err := dialTarget("tel:+447700900123", "ims.example")
	if err != nil || target != "tel:+447700900123" {
		t.Fatal("global number altered")
	}
	if _, err = dialTarget("888", ""); err == nil {
		t.Fatal("missing context accepted")
	}
	if _, err = dialTarget("888\r\nBad: x", "ims.example"); err == nil {
		t.Fatal("invalid dial target accepted")
	}
}

func TestMMTelInviteFitsProxyTunnelBudget(t *testing.T) {
	ua, sock := callTestPair(t)
	ua.cfg.IMSRealm = "ims.mnc033.mcc234.3gppnetwork.org"
	ua.cfg.IMPU = "sip:234330000000001@" + ua.cfg.IMSRealm
	ua.localIP = net.ParseIP("2001:db8:1234:5678:abcd:1234:5678:abcd")
	ua.serviceRoute = "<sip:pcscf.ims.mnc033.mcc234.3gppnetwork.org;lr>"
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { _, err := ua.Dial(ctx, "tel:888"); done <- err }()
	msg, p := readCallMessage(t, sock)
	if msg.GetHeader("P-Preferred-Service") != mmtelService || msg.GetHeader("Accept-Contact") == "" {
		t.Fatal("MMTEL identity lost")
	}
	// Preserve actual compact wire encoding after parsing the captured packet.
	msg.CompactHeaders = true
	if len(msg.Encode()) != len(p.Payload) {
		t.Fatal("size fixture changed the captured wire encoding")
	}
	// Include the negotiated Security-Verify header as well.
	msg.AddHeader("Security-Verify", "ipsec-3gpp;prot=esp;mod=trans;alg=hmac-sha-1-96;ealg=null;spi-c=1234567890;spi-s=1234567891;port-c=32000;port-s=32001")
	t.Logf("complete SIP bytes=%d", len(msg.Encode()))
	if len(msg.Encode()) > 1200 {
		t.Error("SIP + two ESP layers exceed the 1400-byte proxy TUN budget")
	}
	_ = sock.WriteTo(p.SrcIP, p.SrcPort, callReply(msg, 486).Encode())
	<-done
}

func TestNoResponseCallIsBounded(t *testing.T) {
	ua, _ := callTestPair(t)
	ua.inviteResponseTimeout = 20 * time.Millisecond
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	_, err := ua.Dial(ctx, "tel:888")
	if err == nil || err.Error() != "SIP_TX_TIMEOUT" || ua.CallSnapshot()["stage"] != "IDLE" {
		t.Fatal("unanswered transaction retained a call")
	}
	if ua.LastCallTermination()["origin"] != "TIMEOUT" {
		t.Fatal("timeout falsely attributed to a received network rejection")
	}
}
