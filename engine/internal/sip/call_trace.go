package sip

import (
	"crypto/sha256"
	"fmt"
	"strconv"
	"strings"
	"time"
)

// Call diagnostics use structural fields only: no URI, number, credential,
// free-form reason text, SDP addresses or media payload is retained.
func (c *Client) traceID(value string) string {
	h := sha256.Sum256([]byte(c.epoch + ":" + value))
	return fmt.Sprintf("%x", h[:12])
}

func callMethod(m *Message) string {
	method := m.Method
	if m.IsResponse {
		_, method, _ = parseCSeq(m.GetHeader("CSeq"))
	}
	switch method {
	case "INVITE", "ACK", "CANCEL", "BYE", "PRACK", "UPDATE":
		return method
	}
	return ""
}

func reasonCauses(m *Message) []map[string]any {
	var reasons []map[string]any
	for _, header := range m.GetAllHeaders("Reason") {
		for _, value := range contactValues(header) {
			parts := strings.Split(value, ";")
			protocol := strings.ToUpper(strings.TrimSpace(parts[0]))
			if protocol != "Q.850" && protocol != "SIP" {
				continue
			}
			for _, part := range parts[1:] {
				kv := strings.SplitN(strings.TrimSpace(part), "=", 2)
				if len(kv) != 2 || !strings.EqualFold(kv[0], "cause") {
					continue
				}
				n, err := strconv.Atoi(strings.TrimSpace(kv[1]))
				if err == nil && ((protocol == "Q.850" && n >= 0 && n <= 127) || (protocol == "SIP" && n >= 100 && n <= 699)) {
					reasons = append(reasons, map[string]any{"protocol": protocol, "cause": n})
				}
			}
		}
	}
	return reasons
}

func (c *Client) traceCallMessage(direction string, m *Message) {
	method := callMethod(m)
	if c.cfg.Logger == nil || method == "" {
		return
	}
	seq, _, valid := parseCSeq(m.GetHeader("CSeq"))
	row := map[string]any{"protocol": "sip", "stage": "call_signaling", "slot": c.cfg.Slot,
		"session": c.epoch, "direction": direction, "method": method, "status": m.StatusCode,
		"dialog": c.traceID(m.GetHeader("Call-ID")), "transaction": c.traceID(extractBranch(m.GetHeader("Via"))),
		"wireBytes": len(m.Encode()), "cseqValid": valid, "cseq": seq, "bodyLength": len(m.Body), "reasonCauses": reasonCauses(m),
		"authorizationPresent": m.GetHeader("Authorization") != "" || m.GetHeader("Proxy-Authorization") != "",
		"contactPresent":       m.GetHeader("Contact") != "", "routeHeaders": len(m.GetAllHeaders("Route")),
		"recordRouteHeaders":       len(m.GetAllHeaders("Record-Route")),
		"localPhoneContextPresent": strings.Contains(m.RequestURI, ";phone-context="),
		"preferredServiceMmtel":    m.GetHeader("P-Preferred-Service") == mmtelService,
		"preferredIdentityPresent": m.GetHeader("P-Preferred-Identity") != ""}
	if m.IsResponse {
		c.mu.Lock()
		tx := c.pendingTx[extractBranch(m.GetHeader("Via"))]
		row["responseMatched"] = tx != nil && tx.matches(m)
		c.mu.Unlock()
	} else if direction == "out" {
		row["sendState"] = "ATTEMPT"
	}
	for _, header := range []string{"Require", "Supported"} {
		var tokens []string
		for _, value := range m.GetAllHeaders(header) {
			for _, item := range strings.Split(value, ",") {
				switch token := strings.ToLower(strings.TrimSpace(item)); token {
				case "100rel", "precondition", "timer", "sec-agree":
					tokens = append(tokens, token)
				}
			}
		}
		row[strings.ToLower(header)] = tokens
	}
	if n, err := strconv.ParseUint(strings.TrimSpace(m.GetHeader("RSeq")), 10, 32); err == nil {
		row["rseq"] = n
	}
	if fields := strings.Fields(m.GetHeader("RAck")); len(fields) == 3 && fields[2] == "INVITE" {
		a, e1 := strconv.ParseUint(fields[0], 10, 32)
		b, e2 := strconv.ParseUint(fields[1], 10, 31)
		if e1 == nil && e2 == nil {
			row["rack"] = []uint64{a, b}
		}
	}
	if strings.EqualFold(strings.TrimSpace(m.GetHeader("Content-Type")), "application/sdp") {
		codecs := make(map[string]bool)
		preconditions := false
		for _, line := range strings.Split(string(m.Body), "\n") {
			line = strings.TrimSpace(line)
			if strings.HasPrefix(line, "m=audio ") {
				fields := strings.Fields(line)
				if len(fields) > 3 {
					for _, pt := range fields[3:] {
						if pt == "0" {
							codecs["PCMU"] = true
						}
						if pt == "8" {
							codecs["PCMA"] = true
						}
					}
				}
			}
			if strings.HasPrefix(line, "a=rtpmap:") {
				f := strings.Fields(line)
				if len(f) == 2 {
					name := strings.ToUpper(strings.SplitN(f[1], "/", 2)[0])
					switch name {
					case "PCMU", "PCMA", "AMR", "AMR-WB", "TELEPHONE-EVENT":
						codecs[name] = true
					}
				}
			}
			if strings.HasPrefix(line, "a=curr:") || strings.HasPrefix(line, "a=des:") || strings.HasPrefix(line, "a=conf:") {
				preconditions = true
			}
		}
		row["mediaCodecs"], row["mediaPreconditions"] = codecs, preconditions
	}
	c.cfg.Logger.Auth(row)
}

func (c *Client) traceCallAction(action string, dlg *callDialog) {
	if c.cfg.Logger != nil {
		c.cfg.Logger.Auth(map[string]any{"protocol": "sip", "stage": "call_action", "slot": c.cfg.Slot, "session": c.epoch, "action": action, "dialog": c.traceID(dlg.sipCallID)})
	}
}

func (c *Client) LastCallTermination() map[string]any {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := make(map[string]any, len(c.lastCallTermination))
	for k, v := range c.lastCallTermination {
		out[k] = v
	}
	return out
}

func (c *Client) callTermination(dlg *callDialog, reason string) map[string]any {
	source := "LOCAL"
	if strings.HasPrefix(reason, "SIP_") {
		if n, err := strconv.Atoi(strings.TrimPrefix(reason, "SIP_")); err == nil && n >= 300 && n <= 699 {
			source = "NETWORK_RESPONSE"
		}
	}
	if reason == "SIP_TX_TIMEOUT" {
		source = "TIMEOUT"
	}
	if strings.HasPrefix(reason, "REMOTE_") {
		source = "REMOTE_REQUEST"
	}
	row := map[string]any{"reason": reason, "origin": source, "phase": dlg.stage, "dialog": c.traceID(dlg.sipCallID), "atMs": time.Now().UnixMilli()}
	if strings.HasPrefix(reason, "SIP_") {
		if n, err := strconv.Atoi(strings.TrimPrefix(reason, "SIP_")); err == nil {
			row["sipStatus"] = n
		}
	}
	return row
}
