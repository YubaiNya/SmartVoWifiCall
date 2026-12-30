package ikev2

import (
	"bytes"
	"encoding/binary"
	"net"
	"testing"

	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/config"
)

func TestIMSChildRequestFamilies(t *testing.T) {
	for _, tt := range []struct {
		mcc, mnc string
		attrs    []byte
		types    []byte
	}{
		{"234", "10", []byte{1, 3, 20, 8, 10, 21}, []byte{7, 8}},
		{"234", "33", []byte{8, 10, 21}, []byte{8}},
		{"454", "03", []byte{1, 3, 20}, []byte{7}},
	} {
		t.Run(tt.mcc+tt.mnc, func(t *testing.T) {
			h, ok := config.LookupCarrierHint(tt.mcc, tt.mnc)
			if !ok {
				t.Fatal("missing carrier")
			}
			cp, ts := (SessionConfig{DualStackIMS: h.DualStackIMS, PreferIPv6: h.PreferIPv6}).imsChildRequest()
			want := []byte{CFGRequest, 0, 0, 0}
			for _, id := range tt.attrs {
				want = append(want, 0, id, 0, 0)
			}
			if !bytes.Equal(cp, want) {
				t.Fatalf("CP=%x want %x", cp, want)
			}
			if int(ts[0]) != len(tt.types) {
				t.Fatalf("wrong selector count %d", ts[0])
			}
			ts = ts[4:]
			for _, id := range tt.types {
				want := BuildTSAll(id == 8)[4:]
				if !bytes.HasPrefix(ts, want) {
					t.Fatalf("missing TS type %d", id)
				}
				ts = ts[len(want):]
			}
			if len(ts) != 0 {
				t.Fatal("extra selectors")
			}
		})
	}
}

func TestConfigReplySelectsMatchingPair(t *testing.T) {
	addr4 := net.ParseIP("192.0.2.1").To4()
	pcscf4 := net.ParseIP("192.0.2.2").To4()
	addr6 := net.ParseIP("2001:db8::1").To16()
	pcscf6 := net.ParseIP("2001:db8::2").To16()
	attr := func(id uint16, v []byte) []byte {
		b := make([]byte, 4)
		binary.BigEndian.PutUint16(b, id)
		binary.BigEndian.PutUint16(b[2:], uint16(len(v)))
		return append(b, v...)
	}
	a4 := attr(AttrInternalIP4Addr, addr4)
	a6 := attr(AttrInternalIP6Addr, append(addr6, 64))
	p4 := attr(AttrPCSCFIP4Addr, pcscf4)
	p6 := attr(AttrPCSCFIP6Addr, pcscf6)
	for _, malformed := range [][]byte{
		attr(AttrInternalIP6Addr, append(addr4.To16(), 64)),
		attr(AttrPCSCFIP6Addr, pcscf4.To16()),
		attr(AttrInternalIP6Addr, append(addr6, 129)),
	} {
		if _, err := ParseCFGReply(append([]byte{CFGReply, 0, 0, 0}, malformed...)); err == nil {
			t.Fatal("invalid IPv6 attribute accepted")
		}
	}
	second := net.ParseIP("2001:db8::3").To16()
	reply := bytes.Join([][]byte{{CFGReply, 0, 0, 0}, p6, a6, attr(AttrPCSCFIP6Addr, second)}, nil)
	assigned, err := ParseCFGReply(reply)
	if err != nil || !assigned.LocalIP.Equal(addr6) || len(assigned.PCSCF) != 2 ||
		!assigned.PCSCF[0].Equal(pcscf6) || !assigned.PCSCF[1].Equal(second) {
		t.Fatal("IPv6-only reply must preserve both P-CSCF servers in order")
	}
	for _, tt := range []struct {
		name          string
		fields        [][]byte
		local, server net.IP
	}{
		{"ipv4-server-first", [][]byte{p4, a4, a6}, addr4, pcscf4},
		{"ipv6-server-last", [][]byte{a6, a4, p6}, addr6, pcscf6},
		{"both-use-first-server", [][]byte{a4, a6, p4, p6}, addr4, pcscf4},
		{"skip-unusable-server", [][]byte{p4, p6, a6}, addr6, pcscf6},
	} {
		t.Run(tt.name, func(t *testing.T) {
			cfg, err := ParseCFGReply(append([]byte{CFGReply, 0, 0, 0}, bytes.Join(tt.fields, nil)...))
			if err != nil || !cfg.LocalIP.Equal(tt.local) || len(cfg.PCSCF) != 1 || !cfg.PCSCF[0].Equal(tt.server) {
				t.Fatalf("no matching local address and P-CSCF: %+v, %v", cfg, err)
			}
		})
	}
}
