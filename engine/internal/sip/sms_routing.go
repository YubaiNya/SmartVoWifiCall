package sip

import (
	"context"
	"fmt"
	"net"
	"regexp"
	"strconv"
	"strings"

	"github.com/YubaiNya/SmartVoWifiCall/engine/internal/simauth"
)

var (
	globalSMSNumber = regexp.MustCompile("^[+][1-9][0-9]{1,14}$")
	psiUser         = regexp.MustCompile("^[a-zA-Z0-9_.+-]{1,64}$")
	psiHost         = regexp.MustCompile("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?([.][a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$")
)

// EF_PSISMSC selects the IMS service, not the address encoded in RP-DATA.
// Support only global tel URIs and simple SIP identities in the home realm.
// Never allow a card value to select a peer, transport, password or SIP headers.
func validServiceIdentity(psi, realm string) bool {
	if len(psi) > 255 || realm == "" {
		return false
	}
	scheme, address, ok := strings.Cut(psi, ":")
	if !ok {
		return false
	}
	if strings.EqualFold(scheme, "tel") {
		return globalSMSNumber.MatchString(address)
	}
	if !strings.EqualFold(scheme, "sip") {
		return false
	}
	aor, params, hasParams := strings.Cut(address, ";")
	if hasParams && !strings.EqualFold(params, "user=phone") {
		return false
	}
	user, host, hasUser := strings.Cut(aor, "@")
	if !hasUser {
		host = aor
	} else if !psiUser.MatchString(user) {
		return false
	}
	if hasParams && (!hasUser || !globalSMSNumber.MatchString(user)) {
		return false
	}
	return psiHost.MatchString(host) && (strings.EqualFold(host, realm) ||
		strings.HasSuffix(strings.ToLower(host), "."+strings.ToLower(realm)))
}

// A public SIP identity may be an alias. Only use a global telephone
// identity supplied in the successful REGISTER, never one from an SMS.
func smsAssociatedTel(headers []string) string {
	for _, line := range headers {
		for _, field := range contactValues(line) {
			uri := smsURI(field)
			if !strings.HasPrefix(uri, "tel:+") {
				continue
			}
			number, _, _ := strings.Cut(uri[4:], ";")
			if globalSMSNumber.MatchString(number) {
				return "tel:" + number
			}
		}
	}
	return ""
}

func (c *Client) smsTransaction(m *Message) {
	port, rport := c.localPort(), ";rport"
	if c.cfg.O2SMS && c.protectedPort.Load() != 0 {
		// In protected UDP IMS, messages to the UE use its server port.
		// rport would override sent-by with the outgoing client port.
		port, rport = c.contactPort(), ""
	}
	m.SetHeader("Via", fmt.Sprintf("SIP/2.0/UDP %s;branch=z9hG4bK%s%s", net.JoinHostPort(c.localIP.String(), strconv.Itoa(int(port))), randHex(8), rport))
	m.SetHeader("CSeq", fmt.Sprintf("%d MESSAGE", c.cseq.Add(1)))
}

func (c *Client) smsMessage(target string, body []byte) *Message {
	from := c.effectiveFromURI()
	// TS 24.341 5.3.1.2: the service centre PSI may be a SIP URI. Keep
	// the RP destination and the TPDU intact. Reports go to their own gateway.
	if c.cfg.O2SMS && len(body) > 0 && body[0] == RPDataMS2N && strings.HasPrefix(target, "tel:+") {
		target = "sip:" + target[4:] + "@" + c.cfg.IMSRealm + ";user=phone"
		c.mu.Lock()
		if c.associatedTel != "" {
			from = c.associatedTel
		}
		c.mu.Unlock()
	}
	m := &Message{Method: "MESSAGE", RequestURI: target, Body: body, CompactHeaders: c.cfg.O2SMS}
	c.smsTransaction(m)
	m.AddHeader("Max-Forwards", "70")
	identity := "<" + from + ">"
	m.AddHeader("From", identity+";tag="+randHex(6))
	if c.cfg.O2SMS {
		m.AddHeader("P-Preferred-Identity", identity)
		if len(body) > 0 && body[0] == RPDataMS2N {
			// Select an SMS-capable service without forking a billable request.
			m.AddHeader("Accept-Contact", "*;+g.3gpp.smsip;explicit;require")
			m.AddHeader("Request-Disposition", "no-fork")
		}
	}
	m.AddHeader("To", "<"+target+">")
	m.AddHeader("Call-ID", "sms-"+randHex(16))
	m.AddHeader("Content-Type", "application/vnd.3gpp.sms")
	c.mu.Lock()
	sr := c.serviceRoute
	var peerPort uint16
	if c.security != nil && c.security.active {
		peerPort = c.security.peerServer
	}
	c.mu.Unlock()
	if c.cfg.O2SMS && peerPort != 0 {
		// RFC 3329 sec-agree accompanies Security-Verify (added by sendSIP).
		m.AddHeader("Require", "sec-agree")
		m.AddHeader("Proxy-Require", "sec-agree")
		m.AddHeader("Supported", "sec-agree")
		// 3GPP TS 24.341 table B.5-1: the P-CSCF is the first loose
		// route, followed by the Service-Route received at registration.
		first := "sip:" + net.JoinHostPort(c.pcscf.String(), strconv.Itoa(int(peerPort))) + ";lr"
		if sr == "" {
			sr = "<" + first + ">"
		} else if !strings.EqualFold(smsURI(sr), first) {
			sr = "<" + first + ">, " + sr
		}
	}
	if sr != "" {
		m.AddHeader("Route", sr)
	}
	return m
}

// Only an outgoing submission to the configured SMSC may answer an IMS
// challenge. Never use registrar credentials for an inbound sender's URI.
func (c *Client) authorizeSMSSubmit(ctx context.Context, m, resp *Message) bool {
	if !c.cfg.O2SMS || m.Method != "MESSAGE" || len(m.Body) == 0 || m.Body[0] != RPDataMS2N ||
		(resp.StatusCode != 401 && resp.StatusCode != 407) || ctx.Err() != nil {
		return false
	}
	challenge, authorization := "WWW-Authenticate", "Authorization"
	if resp.StatusCode == 407 {
		challenge, authorization = "Proxy-Authenticate", "Proxy-Authorization"
	}
	reject := func(reason string) bool {
		// Record only a fixed category. Never log the challenge or the SMS.
		c.smsTrace("auth_"+reason, resp.StatusCode)
		return false
	}
	h := strings.TrimSpace(resp.GetHeader(challenge))
	if h == "" {
		return reject("missing")
	}
	if len(resp.GetAllHeaders(challenge)) != 1 || len(h) > 2048 ||
		strings.Count(h, "\"")%2 != 0 || strings.ContainsAny(h, "\r\n\x00") {
		return reject("ambiguous")
	}
	if c.protectedPort.Load() == 0 || !c.Registered() {
		return reject("unprotected")
	}
	if !strings.HasPrefix(strings.ToLower(h), "digest ") {
		return reject("scheme")
	}
	params := ParseDigestParams(h)
	realm, alg := params["realm"], params["algorithm"]
	if realm == "" || !strings.EqualFold(realm, c.cfg.IMSRealm) {
		return reject("realm")
	}
	if !strings.EqualFold(alg, "AKAv1-MD5") && !strings.EqualFold(alg, "AKAv2-MD5") {
		return reject("algorithm")
	}
	qop := ""
	if list, ok := params["qop"]; ok {
		for _, option := range strings.Split(list, ",") {
			if strings.EqualFold(strings.TrimSpace(option), "auth") {
				qop = "auth"
				break
			}
		}
		if qop == "" {
			return reject("qop")
		}
	}
	if len(params["opaque"]) > 256 || strings.ContainsAny(params["opaque"]+params["nonce"], "\r\n\"\\\x00") {
		return reject("invalid")
	}
	rand16, autn16, err := DecodeAKANonce(params["nonce"])
	if err != nil {
		return reject("nonce")
	}
	auth, err := c.authenticateIMS(ctx, rand16, autn16)
	if err != nil || auth == nil || auth.Status != simauth.StatusOK || len(auth.RES) == 0 {
		return reject("sim")
	}
	if strings.EqualFold(alg, "AKAv2-MD5") && (len(auth.IK) != 16 || len(auth.CK) != 16) {
		return reject("sim")
	}
	c.mu.Lock()
	sameSA := c.security != nil && c.security.active && c.security.verify == m.GetHeader("Security-Verify")
	c.mu.Unlock()
	if ctx.Err() != nil || !sameSA || !c.Registered() {
		return reject("expired")
	}
	// RFC 3261 sections 22.2/22.3: new transaction, same submission.
	// The MESSAGE digest must not replace the REGISTER security associations.
	c.smsTransaction(m)
	m.SetHeader(authorization, c.imsDigestHeader(m.Method, m.RequestURI, params, realm, alg, qop, auth))
	return true
}
