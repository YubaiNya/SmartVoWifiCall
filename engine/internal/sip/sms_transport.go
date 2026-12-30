package sip

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type smsDelivery struct {
	id           string
	pdu          []byte
	req          *Message
	gateway      string
	ref          byte
	receivedAt   time.Time
	acknowledged bool
	reporting    bool
	report       []byte
}
type smsSubmission struct {
	callID string
	result chan int
}

// Only successful Android delivery receipts are durable. No addresses or PDU
// bytes are stored. The per-SIM fingerprint includes the original TP timestamp.
func (c *Client) loadSMSReceipts() {
	c.smsReceived = make(map[string]*smsDelivery)
	c.smsSent = make(map[byte]*smsSubmission)
	c.smsRefUntil = make(map[byte]time.Time)
	c.smsReceipts = make(map[string]int64)
	if c.cfg.SMSReceiptPath == "" {
		return
	}
	data, err := os.ReadFile(c.cfg.SMSReceiptPath)
	if err == nil && len(data) <= 128*1024 {
		_ = json.Unmarshal(data, &c.smsReceipts)
	}
	if c.smsReceipts == nil {
		c.smsReceipts = make(map[string]int64)
	}
	c.pruneSMSReceipts()
}
func (c *Client) pruneSMSReceipts() {
	cutoff := time.Now().Add(-24 * time.Hour).Unix()
	for id, ts := range c.smsReceipts {
		if len(id) != 64 || ts < cutoff {
			delete(c.smsReceipts, id)
		}
	}
	for len(c.smsReceipts) > 512 {
		var oldest string
		var ts int64 = 1<<63 - 1
		for id, t := range c.smsReceipts {
			if t < ts {
				oldest, ts = id, t
			}
		}
		delete(c.smsReceipts, oldest)
	}
}

// Caller holds c.mu, serializing receipt snapshots across concurrent callbacks.
func (c *Client) saveSMSReceipt(id string) error {
	c.smsReceipts[id] = time.Now().Unix()
	c.pruneSMSReceipts()
	if c.cfg.SMSReceiptPath == "" {
		return nil
	}
	data, err := json.Marshal(c.smsReceipts)
	if err != nil {
		return err
	}
	dir := filepath.Dir(c.cfg.SMSReceiptPath)
	if err = os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".sms-receipt-")
	if err != nil {
		return err
	}
	name := f.Name()
	defer os.Remove(name)
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(name, c.cfg.SMSReceiptPath)
}

// Extract the complete TPDU without decoding/re-encoding its user data.
func decodeSMSRP(raw []byte) (byte, []byte, error) {
	if len(raw) < 5 || raw[0] != RPDataN2MS {
		return 0, nil, errors.New("SMS_RP_INVALID")
	}
	off := 2
	take := func() ([]byte, bool) {
		if off >= len(raw) {
			return nil, false
		}
		n := int(raw[off])
		off++
		if off+n > len(raw) {
			return nil, false
		}
		b := raw[off : off+n]
		off += n
		return b, true
	}
	sc, ok := take()
	if !ok || len(sc) > 12 {
		return 0, nil, errors.New("SMS_SMSC_INVALID")
	}
	if _, ok = take(); !ok {
		return 0, nil, errors.New("SMS_RP_INVALID")
	}
	tp, ok := take()
	if !ok || off != len(raw) || len(tp) < 2 || len(tp) > 232 || tp[0]&3 == 1 || tp[0]&3 == 3 {
		return 0, nil, errors.New("SMS_TPDU_INVALID")
	}
	pdu := append([]byte{byte(len(sc))}, sc...)
	pdu = append(pdu, tp...)
	return raw[1], pdu, nil
}

func smsURI(header string) string {
	values := contactValues(header)
	if len(values) == 0 {
		return ""
	}
	uri := extractURI(values[0])
	if !(strings.HasPrefix(uri, "sip:") || strings.HasPrefix(uri, "sips:") || strings.HasPrefix(uri, "tel:")) {
		return ""
	}
	if strings.ContainsAny(uri, "\r\n\t <>\"\\") {
		return ""
	}
	return uri
}

func (c *Client) handleSMS(req *Message) {
	if strings.ToLower(strings.TrimSpace(strings.SplitN(req.GetHeader("Content-Type"), ";", 2)[0])) != "application/vnd.3gpp.sms" {
		_ = c.sendSIP(c.buildReply(req, 415, "Unsupported Media Type", randHex(6), nil, ""))
		return
	}
	if len(req.Body) < 2 {
		_ = c.sendSIP(c.buildReply(req, 400, "Bad Request", randHex(6), nil, ""))
		return
	}
	if req.Body[0] == 3 || req.Body[0] == 5 {
		cause := 0
		if req.Body[0] == 5 {
			if len(req.Body) < 4 || req.Body[2] < 1 || int(req.Body[2])+3 > len(req.Body) {
				_ = c.sendSIP(c.buildReply(req, 400, "Bad Request", randHex(6), nil, ""))
				return
			}
			cause = int(req.Body[3] & 127)
		}
		c.mu.Lock()
		tx := c.smsSent[req.Body[1]]
		refs := req.GetAllHeaders("In-Reply-To")
		matched := tx != nil && tx.callID != "" && (len(refs) == 0 || (len(refs) == 1 && refs[0] == tx.callID))
		c.mu.Unlock()
		if matched {
			_ = c.sendSIP(c.buildReply(req, 200, "OK", randHex(6), nil, ""))
			if req.Body[0] == 5 && cause == 0 {
				cause = 111
			}
			select {
			case tx.result <- cause:
			default:
			}
			return
		}
		// TS 24.341 5.3.1.2: an explicitly unrelated report must not
		// complete any submit, even when its 8-bit reference was reused.
		if c.cfg.O2SMS && len(refs) != 0 {
			_ = c.sendSIP(c.buildReply(req, 488, "Not Acceptable Here", randHex(6), nil, ""))
			return
		}
		// Late reports without an explicit correlation ID cannot complete another send.
		_ = c.sendSIP(c.buildReply(req, 200, "OK", randHex(6), nil, ""))
		return
	}
	ref, pdu, err := decodeSMSRP(req.Body)
	gateway := smsURI(req.GetHeader("P-Asserted-Identity"))
	if gateway == "" {
		gateway = smsURI(req.GetHeader("From"))
	}
	if err != nil || gateway == "" || req.GetHeader("Call-ID") == "" {
		_ = c.sendSIP(c.buildReply(req, 400, "Bad Request", randHex(6), nil, ""))
		return
	}
	fingerprint := sha256.Sum256(append([]byte(c.cfg.ICCID+"\x00"), pdu...))
	id := hex.EncodeToString(fingerprint[:])
	c.mu.Lock()
	c.pruneSMSReceipts()
	for key, d := range c.smsReceived {
		if time.Since(d.receivedAt) > 10*time.Minute && !d.reporting {
			delete(c.smsReceived, key)
		}
	}
	d := c.smsReceived[id]
	fresh := d == nil
	if fresh {
		if len(c.smsReceived) >= 128 {
			c.mu.Unlock()
			_ = c.sendSIP(c.buildReply(req, 503, "Service Unavailable", randHex(6), nil, ""))
			return
		}
		d = &smsDelivery{id: id, pdu: pdu, req: req, gateway: gateway, ref: ref, receivedAt: time.Now(), acknowledged: c.smsReceipts[id] != 0}
		if d.acknowledged {
			d.report = EncodeRPAck(ref)
		}
		c.smsReceived[id] = d
	} else {
		d.req = req
		d.gateway = gateway
		d.ref = ref
	}
	reportReady := d.report != nil
	event := c.smsEvent(d)
	c.mu.Unlock()
	_ = c.sendSIP(c.buildReply(req, 200, "OK", randHex(6), nil, ""))
	if reportReady {
		c.startSMSReport(id)
		return
	}
	if fresh && c.cfg.OnEvent != nil {
		c.cfg.OnEvent("smsReceived", event)
	}
}
func (c *Client) smsEvent(d *smsDelivery) map[string]any {
	tp := d.pdu[1+int(d.pdu[0]):]
	return map[string]any{"smsId": d.id, "pdu": base64.StdEncoding.EncodeToString(d.pdu), "statusReport": tp[0]&3 == 2}
}
func (c *Client) PendingSMS() []map[string]any {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := []map[string]any{}
	for _, d := range c.smsReceived {
		if !d.acknowledged && d.report == nil {
			out = append(out, c.smsEvent(d))
		}
	}
	return out
}
func (c *Client) AcknowledgeSMS(id string, result int, report []byte) error {
	if result < 1 || result > 4 || len(report) > 232 {
		return errors.New("SMS_ACK_INVALID")
	}
	c.mu.Lock()
	d := c.smsReceived[id]
	if d == nil {
		c.mu.Unlock()
		return errors.New("SMS_ACK_STALE")
	}
	if d.report == nil {
		if result == 1 {
			// Android already accepted the PDU. Preserve this fact even if disk fails.
			d.acknowledged = true
			d.report = EncodeRPAck(d.ref)
			if err := c.saveSMSReceipt(id); err != nil {
				c.smsTrace("receipt_store_failed", 0)
			}
		} else {
			cause := byte(41)
			if result == 3 {
				cause = 22
			}
			d.report = []byte{4, d.ref, 1, cause}
		}
		if len(report) > 0 {
			d.report = append(d.report, 0x41, byte(len(report)))
			d.report = append(d.report, report...)
		}
	}
	c.mu.Unlock()
	c.startSMSReport(id)
	return nil
}
func (c *Client) startSMSReport(id string) {
	c.mu.Lock()
	d := c.smsReceived[id]
	if d == nil || d.reporting || d.report == nil || c.closed {
		c.mu.Unlock()
		return
	}
	d.reporting = true
	body := append([]byte(nil), d.report...)
	body[1] = d.ref
	target, callID := d.gateway, d.req.GetHeader("Call-ID")
	c.wg.Add(1)
	c.mu.Unlock()
	go func() {
		defer c.wg.Done()
		m := c.smsMessage(target, body)
		m.AddHeader("In-Reply-To", callID)
		ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
		defer cancel()
		resp, err := c.sendRequestWaitFinal(ctx, extractBranch(m.GetHeader("Via")), m)
		status := 0
		if resp != nil {
			status = resp.StatusCode
		}
		c.smsTrace("delivery_report", status)
		c.mu.Lock()
		d.reporting = false
		// Failed Android deliveries may be retried when the network redelivers.
		if !d.acknowledged && err == nil && status >= 200 && status < 300 {
			delete(c.smsReceived, id)
		}
		c.mu.Unlock()
	}()
}
func (c *Client) smsTrace(stage string, status int) {
	if c.cfg.Logger != nil {
		c.cfg.Logger.Auth(map[string]any{"protocol": "sip", "stage": "sms_" + stage, "slot": c.cfg.Slot, "status": status})
	}
}

// Keep only bounded numeric network diagnostics. SIP reason phrases,
// warning text, headers and the RP payload can contain subscriber data.
func (c *Client) smsRejection(resp *Message) {
	if c.cfg.Logger == nil {
		return
	}
	fields := map[string]any{"protocol": "sip", "stage": "sms_rejection", "slot": c.cfg.Slot, "status": resp.StatusCode,
		"www": resp.GetHeader("WWW-Authenticate") != "", "proxy": resp.GetHeader("Proxy-Authenticate") != ""}
	// Classify a bare refusal without persisting network-provided strings.
	phrase := strings.ToLower(strings.TrimSpace(resp.Reason))
	fields["standardUnauthorized"] = phrase == "unauthorized" || phrase == "unauthorised"
	fields["hasReason"] = resp.GetHeader("Reason") != ""
	fields["hasWarning"] = resp.GetHeader("Warning") != ""
	fields["hasSecurityServer"] = resp.GetHeader("Security-Server") != ""
	fields["reasonCauses"] = reasonCauses(resp)
	if w := strings.Fields(resp.GetHeader("Warning")); len(w) > 0 {
		if n, err := strconv.ParseUint(w[0], 10, 10); err == nil && n >= 300 && n < 400 {
			fields["warningCode"] = n
		}
	}
	c.cfg.Logger.Auth(fields)
}

// smsc is Android's encoded SC address (length + TOA + BCD), or an explicitly
// read E.164 SC address. Empty identities are never replaced with an IMS realm.
func smsServiceCentre(smsc string) (string, []byte, error) {
	if strings.HasPrefix(smsc, "+") {
		if len(smsc) < 3 || len(smsc) > 21 {
			return "", nil, errors.New("SMS_SMSC_INVALID")
		}
		for _, ch := range smsc[1:] {
			if ch < '0' || ch > '9' {
				return "", nil, errors.New("SMS_SMSC_INVALID")
			}
		}
		return "tel:" + smsc, encodeBCDAddress(smsc, true), nil
	}
	raw, err := hex.DecodeString(smsc)
	if err != nil || len(raw) < 3 || int(raw[0]) != len(raw)-1 || len(raw) > 13 || raw[1]&0x80 == 0 {
		return "", nil, errors.New("SMS_SMSC_REQUIRED")
	}
	digits := len(raw[2:]) * 2
	if raw[len(raw)-1]>>4 == 15 {
		digits--
	}
	number := decodeAddress(raw[1], digits, raw[2:])
	if number == "" {
		return "", nil, errors.New("SMS_SMSC_INVALID")
	}
	for _, ch := range strings.TrimPrefix(number, "+") {
		if ch < '0' || ch > '9' {
			return "", nil, errors.New("SMS_SMSC_INVALID")
		}
	}
	return "tel:" + number, raw[1:], nil
}

func validateSubmitPDU(tp []byte) bool {
	if len(tp) < 8 || len(tp) > 232 || tp[0]&3 != 1 {
		return false
	}
	digits := int(tp[2])
	if digits < 1 || digits > 20 {
		return false
	}
	off := 4 + (digits+1)/2
	if off+2 >= len(tp) {
		return false
	}
	dcs := tp[off+1]
	off += 2
	switch (tp[0] >> 3) & 3 {
	case 1, 3:
		off += 7
	case 2:
		off++
	}
	if off >= len(tp) {
		return false
	}
	udl := int(tp[off])
	off++
	gsm7 := dcs&0xc0 == 0 && dcs&0x0c == 0 || dcs&0xf0 == 0xc0 || dcs&0xf0 == 0xd0 || dcs&0xf0 == 0xf0 && dcs&4 == 0
	n := udl
	if gsm7 {
		n = (udl*7 + 7) / 8
	}
	if n > 140 || off+n != len(tp) {
		return false
	}
	if tp[0]&0x40 != 0 && (n == 0 || int(tp[off])+1 > n) {
		return false
	}
	return true
}

func (c *Client) SendSMSPDU(ctx context.Context, smsc string, tp []byte) (map[string]any, error) {
	return c.SendSMSPDUWithPSI(ctx, smsc, tp, "")
}

// SendSMSPDUWithPSI uses the optional card-provisioned service identity for
// this submission only. Never substitute it for the RP service centre.
func (c *Client) SendSMSPDUWithPSI(ctx context.Context, smsc string, tp []byte, psi string) (map[string]any, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !c.Registered() {
		return nil, errors.New("IMS_NOT_REGISTERED")
	}
	if c.cfg.O2SMS && c.protectedPort.Load() == 0 {
		return nil, errors.New("SMS_PROTECTION_REQUIRED")
	}
	if psi != "" && (!c.cfg.O2SMS || !validServiceIdentity(psi, c.cfg.IMSRealm)) {
		return nil, errors.New("SMS_PSI_INVALID")
	}
	if !validateSubmitPDU(tp) {
		return nil, errors.New("SMS_TPDU_INVALID")
	}
	if smsc == "" {
		smsc = c.cfg.SMSC
	}
	target, sc, err := smsServiceCentre(smsc)
	if err != nil {
		return nil, err
	}
	c.mu.Lock()
	var ref byte
	found := false
	for i := 0; i < 256; i++ {
		r := byte(c.rpRef.Add(1))
		if c.smsSent[r] == nil && time.Now().After(c.smsRefUntil[r]) {
			ref = r
			found = true
			break
		}
	}
	if !found {
		c.mu.Unlock()
		return nil, errors.New("SMS_BUSY")
	}
	tx := &smsSubmission{result: make(chan int, 1)}
	c.smsSent[ref] = tx
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		delete(c.smsSent, ref)
		c.smsRefUntil[ref] = time.Now().Add(2 * time.Minute)
		c.mu.Unlock()
	}()
	body := append([]byte{0, ref, 0, byte(len(sc))}, sc...)
	body = append(body, byte(len(tp)))
	body = append(body, tp...)
	m := c.smsMessage(target, body)
	if psi != "" {
		m.RequestURI = psi
		m.SetHeader("To", "<"+psi+">")
		c.smsTrace("route_sim_psi", 0)
	} else if c.cfg.O2SMS {
		c.smsTrace("route_smsc", 0)
	}
	c.mu.Lock()
	tx.callID = m.GetHeader("Call-ID")
	c.mu.Unlock()
	ctx, cancel := context.WithTimeout(ctx, 65*time.Second)
	defer cancel()
	resp, err := c.sendRequestWaitFinal(ctx, extractBranch(m.GetHeader("Via")), m)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode == 401 || resp.StatusCode == 407 {
		// A report may arrive while the SIM is processing the challenge.
		// Never follow a contradictory report with another transaction.
		if len(tx.result) == 0 && c.authorizeSMSSubmit(ctx, m, resp) && len(tx.result) == 0 {
			c.smsTrace("auth_retry", resp.StatusCode)
			resp, err = c.sendRequestWaitFinal(ctx, extractBranch(m.GetHeader("Via")), m)
			if err != nil {
				return nil, err
			}
		}
	}
	c.smsTrace("submit_response", resp.StatusCode)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		c.smsRejection(resp)
		if (resp.StatusCode == 401 && strings.TrimSpace(resp.GetHeader("WWW-Authenticate")) == "") ||
			(resp.StatusCode == 407 && strings.TrimSpace(resp.GetHeader("Proxy-Authenticate")) == "") {
			return nil, fmt.Errorf("SMS_SIP_%d_NO_CHALLENGE", resp.StatusCode)
		}
		return nil, fmt.Errorf("SMS_SIP_%d", resp.StatusCode)
	}
	select {
	case cause := <-tx.result:
		c.smsTrace("submit_report", cause)
		if cause != 0 {
			return nil, fmt.Errorf("SMS_RP_ERROR_%d", cause)
		}
		return map[string]any{"statusCode": resp.StatusCode, "rpAck": true, "messageRef": int(tp[1])}, nil
	case <-ctx.Done():
		return nil, errors.New("SMS_RP_TIMEOUT")
	case <-c.stopCh:
		return nil, net.ErrClosed
	}
}
