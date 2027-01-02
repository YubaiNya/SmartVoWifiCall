package runtime

import (
	"context"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/behavior"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/config"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/diag"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/ikev2"
	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/simauth"
)

// rejectInitResponder answers every IKE_SA_INIT with one error notify and counts requests.
func rejectInitResponder(t *testing.T, notifyType uint16, seen *atomic.Int32) *net.UDPConn {
	t.Helper()
	pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pc.Close() })
	go func() {
		buf := make([]byte, 4096)
		for {
			n, addr, err := pc.ReadFromUDP(buf)
			if err != nil {
				return
			}
			h, _, err := ikev2.DecodePacket(buf[:n])
			if err != nil {
				continue
			}
			seen.Add(1)
			body := []byte{0, 0, byte(notifyType >> 8), byte(notifyType)}
			payloads := []ikev2.Payload{{Type: ikev2.PayloadNotify, Body: body}}
			resp := ikev2.EncodePacket(ikev2.Header{SPIi: h.SPIi, Exchange: ikev2.ExchangeIKESAInit, Flags: ikev2.FlagResponse, MessageID: 0}, payloads)
			_, _ = pc.WriteToUDP(resp, addr)
		}
	}()
	return pc
}

func TestConnectEndpointsFailsOverOnInitRejection(t *testing.T) {
	var firstSeen, secondSeen atomic.Int32
	first := rejectInitResponder(t, 8195, &firstSeen)
	second := rejectInitResponder(t, 14, &secondSeen)
	cfg := &config.Config{
		Enabled: true, Transport: "system", Slot: 1, ICCID: "8985203000000000001",
		MCC: "454", MNC: "03", MNCLen: 2, IMSRealm: "ims.mnc003.mcc454.3gppnetwork.org",
		IMSI: "454030000000001", SMSC: "+447700900000", IMEI: "351234567890123",
	}
	logger, _ := diag.NewLogger("")
	e := &Engine{
		opts:     Options{Config: cfg, EPDGPort: 500, NattPort: 4500},
		simAuth:  &simauth.MockProvider{KeyMaterial: []byte("failover-key")},
		logger:   logger,
		behavior: behavior.New(),
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	endpoints := []epdgEndpoint{
		{ip: "31.94.76.1", epdgAddr: first.LocalAddr().String(), nattAddr: first.LocalAddr().String()},
		{ip: "31.94.76.6", epdgAddr: second.LocalAddr().String(), nattAddr: second.LocalAddr().String()},
	}
	cli, _, err := e.connectEndpoints(ctx, "", endpoints)
	if cli != nil || err == nil {
		t.Fatalf("expected both rejecting responders to fail, got client=%v err=%v", cli, err)
	}
	if !strings.Contains(err.Error(), "IKE_SA_INIT_REJECTED_NOTIFIES_[14]") {
		t.Fatalf("expected the error from the second address, got %v", err)
	}
	if firstSeen.Load() == 0 || secondSeen.Load() == 0 {
		t.Fatalf("expected both addresses to be contacted: first=%d second=%d", firstSeen.Load(), secondSeen.Load())
	}
}
