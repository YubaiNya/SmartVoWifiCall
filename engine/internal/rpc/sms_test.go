package rpc

import (
	"bytes"
	"context"
	"strings"
	"testing"
)

type smsHandler struct {
	stubHandler
	centre, psi string
	pdu         []byte
	calls       int
}

func (h *smsHandler) SendSMSPDU(_ context.Context, sc string, pdu []byte, psi string) (map[string]any, error) {
	h.centre, h.pdu, h.psi = sc, pdu, psi
	h.calls++
	return nil, nil
}
func (h *smsHandler) PendingSMS() (map[string]any, error)                        { return nil, nil }
func (h *smsHandler) AcknowledgeSMS(string, int, []byte) (map[string]any, error) { return nil, nil }

func TestSMSServiceAddressRPC(t *testing.T) {
	h := &smsHandler{}
	server := &Server{handler: h, ctx: context.Background()}
	params := map[string]any{"smsc": "03912143", "pdu": "AQI="}
	for _, psi := range []string{"", "sip:sc@ims.example"} {
		if psi != "" {
			params["smscPsi"] = psi
		}
		if _, err := server.dispatch("sendSmsPdu", params); err != nil {
			t.Fatal(err)
		}
		if h.centre != "03912143" || !bytes.Equal(h.pdu, []byte{1, 2}) || h.psi != psi {
			t.Fatal("submit arguments changed")
		}
	}
	for _, bad := range []any{123, true, strings.Repeat("a", 256)} {
		params["smscPsi"] = bad
		if _, err := server.dispatch("sendSmsPdu", params); err == nil {
			t.Fatal("invalid service identity accepted")
		}
	}
	if h.calls != 2 {
		t.Fatal("invalid or repeated submission")
	}
}
