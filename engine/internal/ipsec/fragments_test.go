package ipsec

import (
	"bytes"
	"net"
	"testing"
	"time"
)

type fragmentWire struct{ packets [][]byte }

func (w *fragmentWire) SendESP(p []byte) error {
	w.packets = append(w.packets, append([]byte(nil), p...))
	return nil
}
func TestLargeAuthenticatedDatagramsAcrossBothIPFamilies(t *testing.T) {
	for _, ipv6 := range []bool{false, true} {
		key := bytes.Repeat([]byte{42}, 16)
		salt := []byte{1, 2, 3, 4}
		out, _ := NewSA(123, SuiteAESGCM128, key, nil, salt)
		in, _ := NewSA(123, SuiteAESGCM128, key, nil, salt)
		src, dst := net.ParseIP("192.0.2.1"), net.ParseIP("192.0.2.2")
		if ipv6 {
			src = net.ParseIP("2001:db8::1")
			dst = net.ParseIP("2001:db8::2")
		}
		wire := &fragmentWire{}
		sender, _ := NewTunnel(src, out, nil, wire)
		receiver, _ := NewTunnel(dst, nil, in, nil)
		// Include the IMS transport ESP layer: reassemble before authenticating it.
		imsOut, _ := NewSA(456, SuiteNullHMACSHA1, nil, key, nil)
		imsIn, _ := NewSA(456, SuiteNullHMACSHA1, nil, key, nil)
		unused, _ := NewSA(789, SuiteNullHMACSHA1, nil, key, nil)
		if err := sender.InstallUDPProtection(&UDPProtection{PeerIP: dst, LocalPort: 5061, RemotePort: 5060, In: unused, Out: imsOut}); err != nil {
			t.Fatal(err)
		}
		if err := receiver.InstallUDPProtection(&UDPProtection{PeerIP: src, LocalPort: 5060, RemotePort: 5061, In: imsIn, Out: unused}); err != nil {
			t.Fatal(err)
		}
		sock, _ := receiver.BindUDP(5060)
		defer sock.Close()
		payload := bytes.Repeat([]byte("synthetic-sdp"), 400)
		if err := sender.SendUDP(5061, dst, 5060, payload); err != nil {
			t.Fatal(err)
		}
		if len(wire.packets) < 2 {
			t.Fatal("large datagram was not fragmented")
		}
		for i := len(wire.packets) - 1; i >= 0; i-- {
			if len(wire.packets[i])+48 > 1280 {
				t.Fatal("outer IPv6 NAT-T budget exceeded")
			}
			if err := receiver.HandleESP(wire.packets[i]); err != nil {
				t.Fatal(err)
			}
		}
		got, err := sock.ReadFrom(time.Now().Add(time.Second))
		if err != nil || !bytes.Equal(got.Payload, payload) {
			t.Fatal("out-of-order reassembly lost bytes")
		}
		if receiver.Diagnostics()["rxReassembled"] != 1 {
			t.Fatal("reassembly evidence missing")
		}
		if err := receiver.HandleESP(wire.packets[0]); err == nil {
			t.Fatal("ESP replay accepted")
		}
	}
}
func TestFragmentOverlapRejectedAndCacheBounded(t *testing.T) {
	tun := &Tunnel{}
	src, dst := net.ParseIP("2001:db8::1"), net.ParseIP("2001:db8::2")
	if _, err := tun.reassemble(src, dst, 17, 1, 0, true, make([]byte, 16)); err != nil {
		t.Fatal(err)
	}
	if _, err := tun.reassemble(src, dst, 17, 1, 8, false, make([]byte, 16)); err == nil {
		t.Fatal("overlap accepted")
	}
	if _, err := tun.reassemble(src, dst, 17, 1, 16, false, make([]byte, 8)); err == nil {
		t.Fatal("poisoned assembly reused")
	}
	for id := uint32(2); id < 30; id++ {
		_, _ = tun.reassemble(src, dst, 17, id, 0, true, make([]byte, 8))
	}
	if len(tun.fragments) > 8 {
		t.Fatal("fragment memory unbounded")
	}
}
